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
package io.agentscope.durable.agentscope;

import io.agentscope.core.journal.JournalExportSink;
import io.agentscope.core.journal.JournalExporter;
import io.agentscope.core.journal.JournalSchedulers;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.SessionBackend;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One export coordinator per (backend, Thread), shared by every {@code BackendThreadJournal}
 * instance that observes it — the invocation journal and the settlement journal are different
 * instances.
 *
 * <p>It owns three things that must survive journal recreation: the host sinks, the per-sink
 * export cursors, and the failure backoff. All drains funnel through it, so the recorder's async
 * exporter and {@code append}'s former synchronous drain become one serialized path, and a
 * recreated journal resumes from the shared cursor instead of replaying history.
 *
 * <p>Registration is local to the executing host and keyed by the backend instance, so two
 * backends in one process never share a coordinator. A Thread close hook drops the entry, so a
 * finished Thread does not keep its sinks reachable. Lookups never create an entry: a Thread that
 * exports nothing leaves nothing behind.
 *
 * <p>Concurrency: {@link #request} is lock-free (a CAS plus a scheduler hand-off) and may be
 * called while a journal lock is held. Draining runs on the maintenance scheduler, so no journal
 * lock is held while a sink performs I/O.
 */
final class JournalExportCoordinator {
    private static final int MAX_RETRIES = 5;
    private static final int MAX_SLOW_RETRIES = 5;

    /** Backend identity is part of the key so unrelated backends cannot collide on a ThreadKey. */
    private record Key(SessionBackend backend, ThreadKey thread) {}

    private record Cursor(String branch, long seq) {}

    private static final Map<Key, JournalExportCoordinator> COORDINATORS =
            new ConcurrentHashMap<>();

    private final Map<String, JournalExportSink> sinks = new ConcurrentHashMap<>();
    private final Map<String, Cursor> cursors = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
    private final AtomicReference<ThreadJournal> current = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean demand = new AtomicBoolean();
    private final AtomicBoolean retryScheduled = new AtomicBoolean();
    private final AtomicBoolean hooked = new AtomicBoolean();

    private JournalExportCoordinator() {}

    static void register(SessionBackend backend, ThreadKey thread, JournalExportSink sink) {
        if (thread == null || sink == null) return;
        var key = new Key(backend, thread);
        var coordinator =
                COORDINATORS.computeIfAbsent(key, ignored -> new JournalExportCoordinator());
        coordinator.sinks.put(sink.name(), sink);
        if (backend != null && coordinator.hooked.compareAndSet(false, true)) {
            backend.onThreadClosed(thread, () -> COORDINATORS.remove(key));
        }
    }

    /**
     * Looks up an existing coordinator without creating one. A Thread that never registered a sink
     * therefore leaves no map entry behind, and a closed Thread cannot be resurrected by a stray
     * export request.
     */
    static JournalExportCoordinator find(SessionBackend backend, ThreadKey thread) {
        return thread == null ? null : COORDINATORS.get(new Key(backend, thread));
    }

    /** Requests a drain against the newest journal instance; the call never blocks the caller. */
    void request(ThreadJournal log) {
        if (log != null) current.set(log);
        demand.set(true);
        if (!running.compareAndSet(false, true)) return;
        schedule();
    }

    long cursor(String sink) {
        var value = cursors.get(sink);
        return value == null ? 0L : value.seq();
    }

    /**
     * Returns the cursor for {@code branch}, resetting it to the start of that branch when the
     * journal was restored/forked onto a different branch. Positions alone are meaningless across
     * branches, so continuing a stale position would mix two histories or silently skip events.
     */
    long cursor(String sink, String branch) {
        if (branch == null) return cursor(sink);
        return cursors.compute(
                        sink,
                        (key, value) ->
                                value == null || !branch.equals(value.branch())
                                        ? new Cursor(branch, 0L)
                                        : value)
                .seq();
    }

    void advance(String sink, long expected, long next) {
        cursors.compute(
                sink,
                (key, value) -> {
                    long current = value == null ? 0L : value.seq();
                    String branch = value == null ? null : value.branch();
                    // A concurrent drain may have advanced past this batch; the sink is idempotent
                    // by event id, so a repeated acknowledgement is not a conflict.
                    if (current >= next) return new Cursor(branch, current);
                    if (current != expected)
                        throw new IllegalStateException("Export cursor moved for sink " + sink);
                    return new Cursor(branch, next);
                });
    }

    void advance(String sink, String branch, long expected, long next) {
        cursors.compute(
                sink,
                (key, value) -> {
                    if (value != null
                            && branch != null
                            && value.branch() != null
                            && !branch.equals(value.branch()))
                        throw new IllegalStateException(
                                "Export cursor branch changed for sink " + sink);
                    long current = value == null ? 0L : value.seq();
                    String currentBranch = value == null ? branch : value.branch();
                    if (branch != null) currentBranch = branch;
                    if (current >= next) return new Cursor(currentBranch, current);
                    if (current != expected)
                        throw new IllegalStateException("Export cursor moved for sink " + sink);
                    return new Cursor(currentBranch, next);
                });
    }

    private void schedule() {
        try {
            JournalSchedulers.maintenance().schedule(this::drain);
        } catch (RuntimeException rejected) {
            // A rejected/closed scheduler must not latch running forever.
            running.set(false);
            retryLater(1);
        }
    }

    private void drain() {
        try {
            // A request that arrives while a drain is running must not be dropped.
            while (demand.getAndSet(false)) {
                // The journal is read fresh each round: a later invocation may have replaced it,
                // and the shared cursor keeps the delivered prefix continuous across instances.
                var log = current.get();
                if (log == null) break;
                for (var sink : List.copyOf(sinks.values())) drainSink(log, sink);
            }
        } finally {
            running.set(false);
            if (demand.get()) request(current.get());
        }
    }

    private void drainSink(ThreadJournal log, JournalExportSink sink) {
        try {
            var exporter = new JournalExporter(log, sink);
            exporter.drain();
            // accept() only buffers; the sink writes on flush.
            exporter.flush();
            failures.remove(sink.name());
        } catch (RuntimeException failure) {
            int count =
                    failures.computeIfAbsent(sink.name(), key -> new AtomicInteger())
                            .incrementAndGet();
            System.getLogger(JournalExportCoordinator.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Journal export failed for sink "
                                    + sink.name()
                                    + " (attempt "
                                    + count
                                    + ")",
                            failure);
            // A parked turn produces no further commits, so redrive even without a new request.
            // The backoff is bounded: after the slow phase, give up on this tail and let a later
            // commit re-trigger the export instead of retrying forever.
            if (count <= MAX_RETRIES) {
                retryLater(1L << Math.min(count, 5));
            } else if (count <= MAX_RETRIES + MAX_SLOW_RETRIES) {
                retryLater(60);
            } else {
                System.getLogger(JournalExportCoordinator.class.getName())
                        .log(
                                System.Logger.Level.ERROR,
                                "Journal export gave up for sink "
                                        + sink.name()
                                        + " after "
                                        + count
                                        + " attempts; a later commit will retry");
            }
        }
    }

    private void retryLater(long seconds) {
        if (!retryScheduled.compareAndSet(false, true)) return;
        try {
            JournalSchedulers.maintenance()
                    .schedule(
                            () -> {
                                retryScheduled.set(false);
                                request(current.get());
                            },
                            seconds,
                            TimeUnit.SECONDS);
        } catch (RuntimeException rejected) {
            retryScheduled.set(false);
        }
    }
}
