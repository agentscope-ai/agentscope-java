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

package io.agentscope.durable.worker;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.ExecutionRecovery;
import io.agentscope.durable.ExecutionThreads;
import io.agentscope.durable.Executor;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.worker.ExecutionStore.Work;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Hands-side execution and recovery manager, embedded locally or hosted in a separate process.
 * Providers and injected storage remain caller-owned; construction does not start the polling
 * loop. A colocated Brain connects through {@link #localExecutor()} rather than treating this
 * lifecycle component as an {@link Executor}.
 */
public final class WorkerRuntime implements AutoCloseable {
    @Name("io.agentscope.DurableHandsStage")
    @Enabled(false)
    @StackTrace(false)
    private static final class HandsStageEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(HandsStageEvent.class);

        String executionId;
        String turnId;
        String stage;
        String outcome = "error";
        long epoch;

        static HandsStageEvent start(String stage, ExecutionStore.Work work) {
            if (!TYPE.isEnabled()) return null;
            var event = new HandsStageEvent();
            event.stage = stage;
            if (work != null) event.work(work);
            event.begin();
            return event;
        }

        void work(ExecutionStore.Work work) {
            executionId = work.request().executionId();
            turnId = work.request().turnId();
            epoch = work.epoch();
        }
    }

    private final ExecutionStore store;
    private final Function<ExecutionRequest, Executor> resolver;
    private final Function<ExecutionRequest, Optional<String>> authorizeStart;
    private final Duration lease;
    private final Duration observationLease;
    private final Duration poll;
    private final Duration discovery;
    private final Duration retryMaximum;
    private final int parallelism;
    private final int recoveryParallelism;
    private final Consumer<Throwable> errors;
    private final LocalWorkerExecutor localExecutor;
    private final String owner = UUID.randomUUID().toString();
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final Set<String> recovering = ConcurrentHashMap.newKeySet();
    private static final int PENDING_PER_LANE = 256;
    private final Set<String> waitingStarts = new LinkedHashSet<>();
    private final Set<String> waitingRecoveries = new LinkedHashSet<>();
    private final Set<String> parked = new HashSet<>();
    private final Map<String, ProviderCall> providerCalls = new ConcurrentHashMap<>();
    private final Object lifecycle = new Object();
    private final ExecutorService workers;
    private final ExecutorService recoveries;
    private final Set<Thread> ownedThreads = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, r -> daemon(r, "durable-worker-timer"));
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong leaseFailures = new AtomicLong();
    private volatile long lastFailureAt;
    private volatile long lastScanAt;

    public record Status(
            boolean started,
            boolean accepting,
            boolean closed,
            int activeStarts,
            int activeRecoveries,
            int startCapacity,
            int recoveryCapacity,
            long failures,
            long leaseFailures,
            long lastFailureAt,
            long lastScanAt) {}

    public static Builder builder() {
        return new Builder();
    }

    public WorkerRuntime(ExecutionStore store, Map<String, Executor> providers) {
        this(builder().executionStore(store).providers(providers));
    }

    public WorkerRuntime(
            ExecutionStore store,
            Map<String, Executor> providers,
            Duration lease,
            Duration poll,
            int parallelism,
            Consumer<Throwable> errors) {
        this(
                builder()
                        .executionStore(store)
                        .providers(providers)
                        .leaseDuration(lease)
                        .pollInterval(poll)
                        .parallelism(parallelism)
                        .onError(errors));
    }

    /** Resolve a frozen host target before recording any external dispatch attempt. */
    public WorkerRuntime(
            ExecutionStore store,
            Function<ExecutionRequest, Executor> resolver,
            Duration lease,
            Duration poll,
            int parallelism,
            Consumer<Throwable> errors) {
        this(
                builder()
                        .executionStore(store)
                        .resolver(resolver)
                        .leaseDuration(lease)
                        .pollInterval(poll)
                        .parallelism(parallelism)
                        .onError(errors));
    }

    private WorkerRuntime(Builder builder) {
        store = Objects.requireNonNull(builder.store, "store");
        resolver = Objects.requireNonNull(builder.resolver, "resolver");
        authorizeStart = builder.authorizeStart;
        lease = builder.lease;
        observationLease =
                lease.compareTo(Duration.ofSeconds(6)) < 0 ? lease : Duration.ofSeconds(6);
        poll = builder.poll;
        discovery = builder.discovery == null ? poll : builder.discovery;
        retryMaximum = builder.retryMaximum.compareTo(poll) < 0 ? poll : builder.retryMaximum;
        parallelism = builder.parallelism;
        recoveryParallelism = builder.recoveryParallelism;
        errors = builder.errors;
        localExecutor = new LocalWorkerExecutor(this);
        workers = ExecutionThreads.create(parallelism, "durable-executor", this::trackThread);
        recoveries =
                ExecutionThreads.create(
                        recoveryParallelism, "durable-execution-recovery", this::trackThread);
    }

    private Thread daemon(Runnable action, String name) {
        var thread = new Thread(trackThread(action), name);
        thread.setDaemon(true);
        return thread;
    }

    private Runnable trackThread(Runnable action) {
        return () -> {
            var thread = Thread.currentThread();
            ownedThreads.add(thread);
            try {
                action.run();
            } finally {
                ownedThreads.remove(thread);
            }
        };
    }

    /**
     * Return the stable local Brain endpoint for this Hands runtime.
     *
     * <p>The returned executor is borrowed. Close this {@code WorkerRuntime} to stop Hands
     * execution.
     */
    public LocalWorkerExecutor localExecutor() {
        return localExecutor;
    }

    ExecutionResult admit(ExecutionRequest request) {
        synchronized (lifecycle) {
            if (closed.get() || !accepting.get())
                throw new DurableException(DurableException.Code.UNAVAILABLE, "Worker is draining");
            return store.admit(request);
        }
    }

    ExecutionResult queryExecution(ExecutionRequest request) {
        return store.query(request);
    }

    ExecutionResult cancelExecution(ExecutionRequest request) {
        return store.cancel(request);
    }

    OutputPage readOutput(ExecutionRequest request, long offset) {
        return store.output(request, offset);
    }

    public Status status() {
        synchronized (lifecycle) {
            return new Status(
                    started.get(),
                    accepting.get(),
                    closed.get(),
                    active.size() - recovering.size(),
                    recovering.size() - parked.size(),
                    parallelism,
                    recoveryParallelism,
                    failures.get(),
                    leaseFailures.get(),
                    lastFailureAt,
                    lastScanAt);
        }
    }

    public ExecutionStore.Statistics statistics(int limit) {
        return store.statistics(limit);
    }

    /**
     * Starts this standalone execution engine.
     *
     * <p>Transport hosts such as RocketMqWorker call this internally. Applications call it directly
     * only when embedding WorkerRuntime without a higher-level Hands host.
     */
    public void start() {
        synchronized (lifecycle) {
            if (closed.get() || !accepting.get()) throw new IllegalStateException("Worker stopped");
            if (started.compareAndSet(false, true))
                scheduler.scheduleWithFixedDelay(
                        () -> {
                            try {
                                scan();
                            } catch (RuntimeException error) {
                                report(null, error);
                            }
                        },
                        0,
                        discovery.toMillis(),
                        TimeUnit.MILLISECONDS);
        }
    }

    private void scan() {
        if (closed.get() || !accepting.get()) return;
        // Independent indexes and capacity keep a backlog of slow first calls from hiding controls.
        dispatch(true);
        dispatch(false);
        lastScanAt = System.currentTimeMillis();
    }

    private void dispatch(boolean recovery) {
        synchronized (lifecycle) {
            if (!hasSlot(recovery)) return;
        }
        int capacity = recovery ? recoveryParallelism : parallelism;
        int page = capacity == 0 ? 1000 : (int) Math.max(100, Math.min(1000, 2L * capacity));
        for (var key : store.ready(recovery, page)) {
            synchronized (lifecycle) {
                if (!accepting.get() || !hasSlot(recovery)) return;
                if (!active.contains(key)
                        && !waitingStarts.contains(key)
                        && !waitingRecoveries.contains(key)) startJob(key, recovery);
            }
        }
    }

    /** Queue a targeted delivery locally after durable admission. A full FIFO backpressures its producer. */
    public boolean offer(String key, boolean recovery) {
        synchronized (lifecycle) {
            var pending = recovery ? waitingRecoveries : waitingStarts;
            while (accepting.get() && !closed.get()) {
                if (active.contains(key)
                        || waitingStarts.contains(key)
                        || waitingRecoveries.contains(key)) return true;
                if (hasSlot(recovery)) return startJob(key, recovery);
                if (pending.size() < PENDING_PER_LANE) return pending.add(key);
                try {
                    lifecycle.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE,
                            "Execution admission interrupted",
                            interrupted);
                }
            }
            return false;
        }
    }

    private boolean hasSlot(boolean recovery) {
        int count =
                recovery ? recovering.size() - parked.size() : active.size() - recovering.size();
        int limit = recovery ? recoveryParallelism : parallelism;
        return limit == 0 || count < limit;
    }

    private boolean startJob(String key, boolean recovery) {
        active.add(key);
        if (recovery) recovering.add(key);
        try {
            (recovery ? recoveries : workers).execute(new Job(key));
            return true;
        } catch (RejectedExecutionException stopped) {
            active.remove(key);
            recovering.remove(key);
            return false;
        }
    }

    private void drainOffers(boolean recovery) {
        var pending = (recovery ? waitingRecoveries : waitingStarts).iterator();
        while (!closed.get() && pending.hasNext() && hasSlot(recovery)) {
            String key = pending.next();
            pending.remove();
            startJob(key, recovery);
        }
    }

    private final class Job implements Runnable {
        private final String key;
        private final ProviderCall call = new ProviderCall();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private Work work;
        private Executor provider;
        private ScheduledFuture<?> renewal;
        private volatile boolean observing;
        private boolean released;
        private boolean retry;

        private Job(String key) {
            this.key = key;
        }

        @Override
        public void run() {
            synchronized (lifecycle) {
                parked.remove(key);
            }
            try {
                process(this, true);
            } catch (RuntimeException error) {
                if (!closed.get()) report(key, error);
            }
        }

        private void renew(Work claimed) {
            try {
                if (store.renew(claimed, observing ? observationLease : lease)) call.cancel();
            } catch (RuntimeException error) {
                leaseFailures.incrementAndGet();
                stopped.set(true);
                call.interrupt();
                report(claimed.request().executionId(), error);
            }
        }

        private boolean observeAgain() {
            synchronized (lifecycle) {
                if (!accepting.get() || closed.get() || stopped.get()) return false;
                // A detached effect waiting for its next observation occupies no call slot.
                recovering.add(key);
                parked.add(key);
                drainOffers(false);
                drainOffers(true);
                lifecycle.notifyAll();
            }
            if (!observing) {
                observing = true;
                if (store.renew(work, observationLease)) call.cancel();
            }
            try {
                scheduler.schedule(
                        () -> {
                            try {
                                recoveries.execute(this);
                            } catch (RejectedExecutionException closing) {
                                finish();
                            }
                        },
                        poll.toMillis(),
                        TimeUnit.MILLISECONDS);
                return true;
            } catch (RejectedExecutionException closing) {
                return false;
            }
        }

        private void finish() {
            if (renewal != null) renewal.cancel(false);
            providerCalls.remove(key, call);
            try {
                if (work != null && !released && !stopped.get() && !closed.get()) {
                    if (call.requested() && !work.cancellationRequested())
                        store.release(work, Duration.ZERO);
                    else if (retry) store.defer(work, poll, retryMaximum);
                    else store.release(work, accepting.get() ? poll : Duration.ZERO);
                }
            } catch (DurableException error) {
                if (error.code() != DurableException.Code.FENCED) throw error;
            } finally {
                finished(key);
                Thread.interrupted();
            }
        }
    }

    private void finished(String key) {
        synchronized (lifecycle) {
            parked.remove(key);
            recovering.remove(key);
            active.remove(key);
            drainOffers(false);
            drainOffers(true);
            lifecycle.notifyAll();
        }
    }

    /** One synchronous sweep for externally driven hosts. Do not mix tick with background start. */
    public void tick() {
        if (started.get()) throw new IllegalStateException("Background Worker already started");
        for (var key : store.ready(1000)) {
            synchronized (lifecycle) {
                if (closed.get()) throw new IllegalStateException("Worker closed");
                if (!accepting.get()) return;
                if (!active.add(key)) continue;
            }
            process(new Job(key), false);
        }
    }

    private void process(Job job, boolean background) {
        boolean retained = false;
        try {
            if (closed.get() || job.stopped.get()) return;
            if (job.work == null) {
                if (!prepare(job)) return;
            } else if (!accepting.get()) {
                return;
            }
            if (job.work.result().state().terminal() && job.work.outputSealed()) return;
            observe(job);
            if (background && !job.released && !job.retry) retained = job.observeAgain();
        } catch (RuntimeException error) {
            job.retry = true;
            throw error;
        } finally {
            if (!retained) job.finish();
        }
    }

    private boolean prepare(Job job) {
        var claimTiming = HandsStageEvent.start("claim", null);
        try {
            job.work = store.claim(job.key, owner + ":" + UUID.randomUUID(), lease).orElse(null);
            if (job.work == null) return false;
            if (claimTiming != null) {
                claimTiming.work(job.work);
                claimTiming.outcome = "acquired";
            }
        } finally {
            if (claimTiming != null && claimTiming.executionId != null) claimTiming.commit();
        }
        var claimed = job.work;
        providerCalls.put(job.key, job.call);
        long interval = Math.max(25, observationLease.toMillis() / 3);
        try {
            job.renewal =
                    scheduler.scheduleWithFixedDelay(
                            () -> job.renew(claimed), interval, interval, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closing) {
            return false;
        }
        if (!claimed.attempted() && !claimed.cancellationRequested()) {
            var denial = authorizeStart.apply(claimed.request());
            if (denial.isPresent()) {
                store.denyStart(claimed, denial.get());
                job.released = true;
                return false;
            }
        }
        job.provider = resolver.apply(claimed.request());
        if (job.provider == null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Worker provider unavailable");
        if (!claimed.attempted() && !claimed.cancellationRequested())
            job.provider.prepareStart(claimed.request());
        job.work = store.begin(claimed, job.provider.capabilities().output());
        return true;
    }

    private void observe(Job job) {
        var before = job.work;
        var provider = job.provider;
        if (job.call.requested() && !before.cancellationRequested())
            before = progress(before, before.attempted(), true, before.result(), null);
        ExecutionResult result;
        OutputPage output = null;
        var timing =
                HandsStageEvent.start(
                        before.cancellationRequested()
                                ? "cancel"
                                : before.attempted() ? "query" : "start",
                        before);
        job.call.enter(before.cancellationRequested());
        try {
            var observed =
                    before.attempted()
                                    && before.result().state() == ExecutionState.RUNNING
                                    && !before.cancellationRequested()
                                    && !before.outputSealed()
                            ? provider.observe(
                                    before.request(),
                                    before.result().handle(),
                                    before.outputOffset())
                            : Optional.<Executor.Observation>empty();
            if (observed.isPresent()) {
                var pair = observed.get();
                result = pair.result();
                if (result.state() == ExecutionState.NOT_FOUND)
                    result =
                            new ExecutionResult(
                                    ExecutionState.UNKNOWN,
                                    before.result().handle(),
                                    null,
                                    "Original operation missing; outcome remains unconfirmed");
                output = pair.output();
            } else {
                result =
                        ExecutionRecovery.resolve(
                                provider,
                                before.request(),
                                before.result(),
                                before.attempted(),
                                before.cancellationRequested());
            }
            if (timing != null) timing.outcome = result.state().name();
        } finally {
            job.call.leave();
            if (timing != null) timing.commit();
        }
        job.retry = result.state() == ExecutionState.UNKNOWN;
        if (job.stopped.get() || closed.get()) return;
        if (before.cancellationRequested() && !before.attempted() && !before.outputSealed())
            output = new OutputPage(0, 0, "", 0, true, null);
        boolean outputAdvanced =
                output != null
                        && (output.terminal() || output.nextOffset() != before.outputOffset());
        if (outputAdvanced || !before.result().equals(result))
            job.released = store.update(before, result, outputAdvanced ? output : null);
        job.work =
                progress(
                        before,
                        before.attempted() || !before.cancellationRequested(),
                        before.cancellationRequested(),
                        result,
                        outputAdvanced ? output : null);
        if (!job.work.outputSealed()
                && (output == null || output.nextOffset() < output.size())
                && !(before.cancellationRequested() && !before.attempted())) drainOutput(job);
    }

    private void drainOutput(Job job) {
        for (int i = 0; i < 16 && !job.stopped.get() && !closed.get(); i++) {
            var before = job.work;
            if (job.call.requested() && !before.cancellationRequested()) return;
            OutputPage page;
            var timing = HandsStageEvent.start("output", before);
            job.call.enter(before.cancellationRequested());
            try {
                page = job.provider.output(before.request(), before.outputOffset());
                if (timing != null) timing.outcome = page.terminal() ? "terminal" : "open";
            } finally {
                job.call.leave();
                if (timing != null) timing.commit();
            }
            if (!page.terminal() && page.nextOffset() == before.outputOffset()) return;
            job.released = store.appendOutput(before, page);
            job.work =
                    progress(
                            before,
                            before.attempted(),
                            before.cancellationRequested(),
                            before.result(),
                            page);
            if (page.terminal() || page.nextOffset() == page.size()) return;
        }
    }

    private static Work progress(
            Work before,
            boolean attempted,
            boolean cancelled,
            ExecutionResult result,
            OutputPage page) {
        return new Work(
                before.key(),
                before.request(),
                before.owner(),
                before.epoch(),
                attempted,
                cancelled,
                result,
                page == null ? before.outputOffset() : page.nextOffset(),
                before.outputSealed() || page != null && page.terminal());
    }

    /** Signals a locally hosted provider after cancellation is durable. */
    public void wakeCancellation(String key) {
        var call = providerCalls.get(key);
        if (call != null) call.cancel();
    }

    private static final class ProviderCall {
        private Thread thread;
        private boolean handlingCancellation;
        private boolean cancelled;

        synchronized void enter(boolean handlingCancellation) {
            thread = Thread.currentThread();
            this.handlingCancellation = handlingCancellation;
            if (!handlingCancellation && cancelled) thread.interrupt();
        }

        synchronized void leave() {
            thread = null;
            if (cancelled) Thread.interrupted();
        }

        synchronized void cancel() {
            if (cancelled) return;
            cancelled = true;
            if (!handlingCancellation) interrupt();
        }

        synchronized void interrupt() {
            if (thread != null) thread.interrupt();
        }

        synchronized boolean requested() {
            return cancelled;
        }
    }

    private void report(String execution, Throwable error) {
        failures.incrementAndGet();
        lastFailureAt = System.currentTimeMillis();
        try {
            errors.accept(
                    execution == null
                            ? error
                            : new DurableException(
                                    DurableException.Code.UNAVAILABLE,
                                    "Worker operation pending: " + execution,
                                    error));
        } catch (RuntimeException reporting) {
            System.getLogger(WorkerRuntime.class.getName())
                    .log(System.Logger.Level.WARNING, "Worker error observer failed", reporting);
        }
    }

    /** Stop admission and discovery. Active provider calls retain their leases until they return. */
    public void quiesce() {
        synchronized (lifecycle) {
            accepting.set(false);
            lifecycle.notifyAll();
        }
    }

    /** Drain active calls, not the lifetime of detached external effects. A replacement continues those. */
    public boolean drain(Duration timeout) throws InterruptedException {
        if (timeout.isNegative()) throw new IllegalArgumentException("Negative drain timeout");
        quiesce();
        long remaining = timeout.toNanos();
        long previous = System.nanoTime();
        synchronized (lifecycle) {
            while (!active.isEmpty()) {
                if (remaining <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                long now = System.nanoTime();
                remaining -= now - previous;
                previous = now;
            }
            return true;
        }
    }

    /** Forced local stop. Never calls provider cancel/close or destroys a remote environment. */
    @Override
    public void close() {
        synchronized (lifecycle) {
            if (!closed.compareAndSet(false, true)) return;
            accepting.set(false);
            lifecycle.notifyAll();
        }
        scheduler.shutdownNow();
        stopJobs(workers);
        stopJobs(recoveries);
        if (!ownedThreads.contains(Thread.currentThread())) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            try {
                for (var executor : List.of(scheduler, workers, recoveries))
                    executor.awaitTermination(
                            Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lifecycle) {
            active.clear();
            waitingStarts.clear();
            waitingRecoveries.clear();
            recovering.clear();
            parked.clear();
            providerCalls.clear();
            lifecycle.notifyAll();
        }
    }

    private void stopJobs(ExecutorService executor) {
        for (var pending : executor.shutdownNow())
            if (pending instanceof Job job) finished(job.key);
    }

    public static final class Builder {
        private ExecutionStore store;
        private Function<ExecutionRequest, Executor> resolver;
        private Function<ExecutionRequest, Optional<String>> authorizeStart =
                request -> Optional.empty();
        private Duration lease = Duration.ofSeconds(30);
        private Duration poll = Duration.ofMillis(100);
        private Duration discovery;
        private Duration retryMaximum = Duration.ofSeconds(30);
        private int parallelism = 4;
        private int recoveryParallelism = 2;
        private Consumer<Throwable> errors =
                error ->
                        System.getLogger(WorkerRuntime.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Worker operation pending",
                                        error);

        private Builder() {}

        /** Use a custom Hands execution ledger. */
        public Builder executionStore(ExecutionStore value) {
            store = Objects.requireNonNull(value);
            return this;
        }

        /** Use the default transactional Hands execution ledger on a borrowed RecordStore. */
        public Builder recordStore(RecordStore value) {
            store = new TransactionalExecutionStore(Objects.requireNonNull(value));
            return this;
        }

        /** Register one fixed execution route. */
        public Builder executor(String route, Executor value) {
            String name = DurableJson.text(route, "executor name");
            Executor executor = Objects.requireNonNull(value);
            return resolver(request -> name.equals(request.call().executor()) ? executor : null);
        }

        public Builder resolver(Function<ExecutionRequest, Executor> value) {
            resolver = Objects.requireNonNull(value);
            return this;
        }

        /** Return a display-safe reason to deny a new start. Errors leave work retryable. */
        public Builder authorizeStart(Function<ExecutionRequest, Optional<String>> value) {
            authorizeStart = Objects.requireNonNull(value);
            return this;
        }

        public Builder providers(Map<String, Executor> values) {
            var frozen = Map.copyOf(values);
            return resolver(request -> frozen.get(request.call().executor()));
        }

        public Builder leaseDuration(Duration value) {
            if (value.toMillis() < 100)
                throw new IllegalArgumentException("Lease must be >= 100ms");
            lease = value;
            return this;
        }

        public Builder pollInterval(Duration value) {
            poll = positive(value);
            return this;
        }

        public Builder discoveryInterval(Duration value) {
            discovery = positive(value);
            return this;
        }

        public Builder retryMaximum(Duration value) {
            retryMaximum = positive(value);
            return this;
        }

        /** Concurrent starts. Zero removes the slot limit. */
        public Builder parallelism(int value) {
            if (value < 0) throw new IllegalArgumentException("Start capacity cannot be negative");
            parallelism = value;
            return this;
        }

        /** Concurrent recovery steps. Zero removes the slot limit. */
        public Builder recoveryParallelism(int value) {
            if (value < 0)
                throw new IllegalArgumentException("Recovery capacity cannot be negative");
            recoveryParallelism = value;
            return this;
        }

        public Builder onError(Consumer<Throwable> value) {
            errors = Objects.requireNonNull(value);
            return this;
        }

        public WorkerRuntime build() {
            return new WorkerRuntime(this);
        }

        private static Duration positive(Duration value) {
            if (value.toMillis() < 1)
                throw new IllegalArgumentException("Positive duration required");
            return value;
        }
    }
}
