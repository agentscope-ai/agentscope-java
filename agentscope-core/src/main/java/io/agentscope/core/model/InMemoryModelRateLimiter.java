/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.model;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Non-blocking in-memory {@link ModelRateLimiter} supporting token-bucket rate limiting and
 * in-flight concurrency caps.
 */
public final class InMemoryModelRateLimiter implements ModelRateLimiter {

    private final RateLimitConfig config;
    private final Scheduler scheduler;
    private final LongSupplier nanoTimeSupplier;

    private final Object lock = new Object();
    private final Deque<PendingAcquire> waiters = new ArrayDeque<>();

    private final boolean rateLimited;
    private final double capacity;
    private final double tokensPerNano;
    private double availableTokens;
    private long lastRefillNanos;

    private final Integer maxConcurrent;
    private int inFlight;
    private Disposable refillTask;

    public InMemoryModelRateLimiter(RateLimitConfig config) {
        this(config, Schedulers.parallel(), System::nanoTime);
    }

    InMemoryModelRateLimiter(
            RateLimitConfig config, Scheduler scheduler, LongSupplier nanoTimeSupplier) {
        this.config = Objects.requireNonNull(config, "config");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");

        this.rateLimited = config.getMaxRequests() != null;
        if (this.rateLimited) {
            this.capacity = config.getBurst();
            this.tokensPerNano = (double) config.getMaxRequests() / config.getWindow().toNanos();
            this.availableTokens = this.capacity;
        } else {
            this.capacity = 0;
            this.tokensPerNano = 0;
            this.availableTokens = 0;
        }
        this.lastRefillNanos = nanoTimeSupplier.getAsLong();
        this.maxConcurrent = config.getMaxConcurrentRequests();
    }

    @Override
    public Mono<Permit> acquire(String modelName) {
        // A cancelled subscriber may never receive a permit already granted by the sink.
        return acquirePermit(modelName).doOnDiscard(Permit.class, Permit::release);
    }

    private Mono<Permit> acquirePermit(String modelName) {
        return Mono.create(
                sink -> {
                    PendingAcquire pending = null;
                    Permit immediatePermit = null;
                    RateLimitExceededException immediateError = null;
                    long now = nanoTimeSupplier.getAsLong();

                    synchronized (lock) {
                        refillLocked(now);
                        if (waiters.isEmpty() && canAcquireLocked()) {
                            immediatePermit = consumeLocked();
                        } else if (config.getOverflowStrategy()
                                == RateLimitConfig.OverflowStrategy.FAIL_FAST) {
                            immediateError = exceeded(modelName, estimatedWaitLocked());
                        } else if (config.getMaxWaitTime() != null
                                && config.getMaxWaitTime().isZero()) {
                            immediateError = exceeded(modelName, estimatedWaitLocked());
                        } else {
                            long deadlineNanos =
                                    config.getMaxWaitTime() != null
                                            ? now + config.getMaxWaitTime().toNanos()
                                            : Long.MAX_VALUE;
                            pending = new PendingAcquire(modelName, sink, deadlineNanos);
                            waiters.addLast(pending);
                            scheduleRefillIfNeededLocked();
                        }
                    }

                    if (immediatePermit != null) {
                        sink.success(immediatePermit);
                        return;
                    }
                    if (immediateError != null) {
                        sink.error(immediateError);
                        return;
                    }

                    final PendingAcquire waiter = pending;
                    if (config.getMaxWaitTime() != null) {
                        waiter.timeoutTask =
                                scheduler.schedule(
                                        () -> expireWaiter(waiter),
                                        config.getMaxWaitTime().toNanos(),
                                        TimeUnit.NANOSECONDS);
                    }
                    sink.onCancel(() -> cancelWaiter(waiter));
                });
    }

    private void refillLocked(long now) {
        if (!rateLimited) {
            return;
        }
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            availableTokens = Math.min(capacity, availableTokens + elapsed * tokensPerNano);
            lastRefillNanos = now;
        }
    }

    private boolean canAcquireLocked() {
        boolean concurrencyOk = maxConcurrent == null || inFlight < maxConcurrent;
        boolean tokenOk = !rateLimited || availableTokens >= 1.0;
        return concurrencyOk && tokenOk;
    }

    private Permit consumeLocked() {
        if (rateLimited) {
            availableTokens -= 1.0;
        }
        if (maxConcurrent == null) {
            return Permit.NOOP;
        }
        inFlight++;
        AtomicBoolean released = new AtomicBoolean(false);
        return () -> {
            if (released.compareAndSet(false, true)) {
                synchronized (lock) {
                    inFlight--;
                }
                drainWaiters();
            }
        };
    }

    private Duration estimatedWaitLocked() {
        if (rateLimited && availableTokens < 1.0) {
            long nanos = (long) Math.ceil((1.0 - availableTokens) / tokensPerNano);
            return Duration.ofNanos(Math.max(1L, nanos));
        }
        return null;
    }

    private void scheduleRefillIfNeededLocked() {
        if (!rateLimited || waiters.isEmpty()) {
            return;
        }
        if (maxConcurrent != null && inFlight >= maxConcurrent) {
            return;
        }
        if (refillTask != null && !refillTask.isDisposed()) {
            return;
        }
        Duration wait = estimatedWaitLocked();
        long delayNanos = wait != null ? wait.toNanos() : 1L;
        refillTask =
                scheduler.schedule(
                        () -> {
                            synchronized (lock) {
                                refillTask = null;
                            }
                            drainWaiters();
                        },
                        delayNanos,
                        TimeUnit.NANOSECONDS);
    }

    private void drainWaiters() {
        while (true) {
            PendingAcquire next = null;
            Permit permit = null;
            RateLimitExceededException timeoutError = null;
            long now = nanoTimeSupplier.getAsLong();

            synchronized (lock) {
                refillLocked(now);
                while (!waiters.isEmpty()) {
                    PendingAcquire head = waiters.peekFirst();
                    if (head.done.get()) {
                        waiters.pollFirst();
                        continue;
                    }
                    if (head.deadlineNanos != Long.MAX_VALUE && now >= head.deadlineNanos) {
                        waiters.pollFirst();
                        if (head.done.compareAndSet(false, true)) {
                            next = head;
                            timeoutError = exceeded(head.modelName, estimatedWaitLocked());
                            break;
                        }
                        continue;
                    }
                    if (canAcquireLocked()) {
                        waiters.pollFirst();
                        if (head.done.compareAndSet(false, true)) {
                            next = head;
                            permit = consumeLocked();
                            break;
                        }
                        continue;
                    }
                    scheduleRefillIfNeededLocked();
                    break;
                }
            }

            if (next == null) {
                return;
            }
            next.cancelTimeout();
            if (timeoutError != null) {
                next.sink.error(timeoutError);
            } else {
                next.sink.success(permit);
            }
        }
    }

    private void expireWaiter(PendingAcquire waiter) {
        RateLimitExceededException error = null;
        synchronized (lock) {
            if (waiter.done.compareAndSet(false, true)) {
                waiters.remove(waiter);
                refillLocked(nanoTimeSupplier.getAsLong());
                error = exceeded(waiter.modelName, estimatedWaitLocked());
            }
        }
        if (error != null) {
            waiter.sink.error(error);
            drainWaiters();
        }
    }

    private void cancelWaiter(PendingAcquire waiter) {
        boolean removed = false;
        synchronized (lock) {
            if (waiter.done.compareAndSet(false, true)) {
                removed = waiters.remove(waiter);
            }
        }
        waiter.cancelTimeout();
        if (removed) {
            drainWaiters();
        }
    }

    private static RateLimitExceededException exceeded(String modelName, Duration retryAfter) {
        String message =
                retryAfter != null
                        ? "Model rate limit exceeded; retry after " + retryAfter.toMillis() + "ms"
                        : "Model concurrency limit exceeded";
        return new RateLimitExceededException(message, modelName, retryAfter);
    }

    private static final class PendingAcquire {
        final String modelName;
        final MonoSink<Permit> sink;
        final long deadlineNanos;
        final AtomicBoolean done = new AtomicBoolean(false);
        volatile Disposable timeoutTask;

        PendingAcquire(String modelName, MonoSink<Permit> sink, long deadlineNanos) {
            this.modelName = modelName;
            this.sink = sink;
            this.deadlineNanos = deadlineNanos;
        }

        void cancelTimeout() {
            Disposable task = timeoutTask;
            if (task != null && !task.isDisposed()) {
                task.dispose();
            }
        }
    }
}
