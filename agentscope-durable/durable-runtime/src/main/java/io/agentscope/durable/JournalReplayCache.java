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
package io.agentscope.durable;

import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.JournalHead;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;

/** Best-effort, runtime-local snapshots. No IO or adapter code runs under the cache lock. */
final class JournalReplayCache {
    static final long MAX_PREFIX_BYTES = 16L << 20;
    private static final long MAX_BYTES = 2 * MAX_PREFIX_BYTES;
    private static final long MAX_AGE = Duration.ofMinutes(5).toNanos();

    private record Entry(
            ThreadSpec definition,
            String turn,
            long epoch,
            JournalHead head,
            long created,
            long bytes,
            Object snapshot) {}

    private final LinkedHashMap<ThreadKey, Entry> entries = new LinkedHashMap<>();
    private long bytes;
    private boolean closed;

    synchronized <T> Optional<T> find(Lease lease, Frame frame, Class<T> type) {
        var entry = entries.get(lease.thread());
        if (entry == null || entry.epoch() > lease.epoch()) return Optional.empty();
        var previous = entry.head();
        var current = frame.journalHead();
        // On an append the commit ID changes. At an unchanged position it must match.
        if (!entry.turn().equals(lease.turnId())
                || !entry.definition().equals(frame.definition())
                || !previous.branch().equals(current.branch())
                || previous.replayAfter() != current.replayAfter()
                || previous.position() > current.position()
                || (previous.position() == current.position()
                        && !Objects.equals(previous.commitId(), current.commitId()))
                || System.nanoTime() - entry.created() >= MAX_AGE
                || !type.isInstance(entry.snapshot())) {
            remove(lease);
            return Optional.empty();
        }
        return Optional.of(type.cast(entry.snapshot()));
    }

    synchronized void put(Lease lease, Frame frame, long weight, Object snapshot) {
        var old = entries.get(lease.thread());
        if (closed || (old != null && old.epoch() > lease.epoch())) return;
        remove(lease);
        var oldest = entries.values().iterator();
        while (entries.size() >= 128 || bytes + weight > MAX_BYTES) {
            bytes -= oldest.next().bytes();
            oldest.remove();
        }
        entries.put(
                lease.thread(),
                new Entry(
                        frame.definition(),
                        lease.turnId(),
                        lease.epoch(),
                        frame.journalHead(),
                        System.nanoTime(),
                        weight,
                        snapshot));
        bytes += weight;
    }

    synchronized void remove(Lease lease) {
        var old = entries.get(lease.thread());
        if (old != null && old.epoch() <= lease.epoch()) {
            entries.remove(lease.thread());
            bytes -= old.bytes();
        }
    }

    synchronized void close() {
        closed = true;
        entries.clear();
        bytes = 0;
    }
}
