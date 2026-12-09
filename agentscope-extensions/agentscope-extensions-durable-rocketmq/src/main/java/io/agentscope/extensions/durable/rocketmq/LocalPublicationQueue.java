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
package io.agentscope.extensions.durable.rocketmq;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.ExecutionThreads;
import io.agentscope.durable.worker.TransactionalExecutionStore.ClaimedPublication;
import io.agentscope.durable.worker.TransactionalExecutionStore.Publication;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Function;

/** A credit covers the producing transaction, FIFO wait, send and cursor commit. */
final class LocalPublicationQueue implements AutoCloseable {
    private static final class Entry {
        final ClaimedPublication item;
        final ExecutionTransferEvent queued;
        volatile long renewed;

        Entry(ClaimedPublication item, int depth) {
            this.item = item;
            renewed = item.publication().reservedNanos();
            queued = ExecutionTransferEvent.start("publication-local-queue");
            if (queued != null) {
                queued.update(item.publication().events().get(0));
                queued.queueDepth = depth;
            }
        }

        void dequeued(String outcome) {
            if (queued != null) {
                queued.outcome = outcome;
                queued.commit();
            }
        }
    }

    private final int slots;
    private final int capacity;
    private final LinkedBlockingQueue<Entry> pending;
    private final ExecutorService workers;
    private final Set<Entry> owned = ConcurrentHashMap.newKeySet();
    private final long renewInterval;
    private final Function<List<ClaimedPublication>, List<Boolean>> renew;
    private final Function<Publication, Optional<Publication>> publish;
    private final Consumer<Throwable> errors;
    private final Semaphore credits;
    private boolean started;
    private volatile boolean closed;

    LocalPublicationQueue(
            int slots,
            int waiting,
            Duration lease,
            Function<List<ClaimedPublication>, List<Boolean>> renew,
            Function<Publication, Optional<Publication>> publish,
            Consumer<Throwable> errors) {
        this.slots = slots;
        capacity = Math.addExact(slots, waiting);
        credits = new Semaphore(capacity, true);
        pending = new LinkedBlockingQueue<>(capacity);
        workers = ExecutionThreads.create(slots, "durable-hands-publish");
        renewInterval = lease.toNanos() / 3;
        this.renew = renew;
        this.publish = publish;
        this.errors = errors;
    }

    synchronized void start() {
        if (started || closed) return;
        started = true;
        for (int i = 0; i < slots; i++) workers.execute(this::run);
    }

    int capacity() {
        return capacity;
    }

    void acquire(int count) {
        if (closed) throw closedQueue();
        var wait = ExecutionTransferEvent.start("publication-capacity");
        try {
            credits.acquire(count);
            if (wait != null) wait.outcome = "acquired";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE,
                    "Publication admission interrupted",
                    interrupted);
        } finally {
            if (wait != null) {
                wait.requestedPages = count;
                wait.commit();
            }
        }
        if (closed) {
            wakeClosedAdmissions(count);
            throw closedQueue();
        }
    }

    private static DurableException closedQueue() {
        return new DurableException(DurableException.Code.UNAVAILABLE, "Publication queue closed");
    }

    int reserveRepair() {
        // Fair admission allows a failed sender to recover even under sustained local load.
        acquire(1);
        int extra = Math.min(slots - 1, credits.availablePermits());
        return !credits.hasQueuedThreads() && credits.tryAcquire(extra) ? 1 + extra : 1;
    }

    synchronized void release(int count) {
        if (!closed) credits.release(count);
    }

    private synchronized void wakeClosedAdmissions(int count) {
        credits.release(Math.min(count, capacity - credits.availablePermits()));
    }

    int outstanding() {
        return Math.max(0, capacity - credits.availablePermits());
    }

    synchronized void submit(ClaimedPublication item) {
        if (closed) throw closedQueue();
        var entry = new Entry(item, pending.size() + 1);
        owned.add(entry);
        pending.add(entry); // The caller already owns a credit.
    }

    // Healthy queued and in-flight pages keep their token, even when the FIFO takes longer than a
    // lease.
    void renewOwned() {
        long now = System.nanoTime();
        var due = new ArrayList<Entry>();
        for (var entry : owned) {
            if (now - entry.renewed < renewInterval) continue;
            due.add(entry);
            if (due.size() == 128) {
                renew(due);
                due.clear();
            }
        }
        if (!due.isEmpty()) renew(due);
    }

    private void renew(List<Entry> entries) {
        long now = System.nanoTime();
        var renewed = renew.apply(entries.stream().map(e -> e.item).toList());
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            if (renewed.get(i)) entry.renewed = now;
            else if (pending.remove(entry)) {
                entry.dequeued("taken-over");
                owned.remove(entry);
                release(1);
            }
        }
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                var entry = pending.take();
                entry.dequeued("dequeued");
                boolean transferred = false;
                try {
                    // Revalidate an aged page before sending, including after a JVM pause.
                    if (System.nanoTime() - entry.renewed >= renewInterval
                            && !renew.apply(List.of(entry.item)).get(0)) continue;
                    var next = publish.apply(entry.item.publication());
                    if (next.isPresent()) {
                        submit(new ClaimedPublication(entry.item.key(), next.get()));
                        transferred = true;
                    }
                } catch (RuntimeException failure) {
                    errors.accept(failure);
                } finally {
                    owned.remove(entry);
                    if (!transferred) release(1);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        // Waiting producers return the credits as they observe closure.
        wakeClosedAdmissions(capacity);
        workers.shutdownNow();
        pending.clear();
        owned.clear();
    }
}
