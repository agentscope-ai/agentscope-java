/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.agentprotocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies the two properties a hand-written distributed registry gets wrong: a cancel recorded
 * before any lease exists must survive, and a stale owner must not resurrect or erase a lease that
 * was taken over.
 */
class AbstractProtocolTaskRunRegistryTest {

    private static final String TASK = ProtocolTaskLeases.taskKey("task-1");

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final MemStore store = new MemStore();

    @Test
    @DisplayName("a cancel recorded before acquisition is honoured by the run that acquires next")
    void intentBeforeAcquireSurvives() {
        TestRegistry nodeA = registry("node-a");

        // Nobody owns the task yet, so this cannot signal anything ...
        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.NO_LIVE_RUN, nodeA.requestCancel(TASK));
        // ... but it must be durable anyway.
        assertTrue(nodeA.isCancelled(TASK));

        Optional<ProtocolTaskLease> lease = nodeA.tryAcquire(TASK, Duration.ofSeconds(30));
        assertTrue(lease.isPresent(), "acquiring must succeed over an intent-only entry");
        assertTrue(nodeA.isCancelled(TASK), "the intent must be carried into the new lease");
        assertEquals("node-a", lease.get().ownerId());
    }

    @Test
    @DisplayName("a cancel issued on another instance reaches the owner through the shared store")
    void cancelCrossesInstances() {
        TestRegistry nodeA = registry("node-a");
        TestRegistry nodeB = registry("node-b");
        nodeA.tryAcquire(TASK, Duration.ofSeconds(30));

        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.SIGNALLED,
                nodeB.requestCancel(TASK),
                "a live run existed, so the call must report it");
        assertTrue(nodeA.isCancelled(TASK), "the owner sees the intent on its next poll");
        assertTrue(nodeB.isCancelled(TASK));
        assertEquals(List.of("node-a"), store.notified, "the owner is woken instead of waiting");
    }

    @Test
    @DisplayName("a repeated cancel reuses the recorded intent instead of writing again")
    void repeatedCancelWritesOnce() {
        TestRegistry nodeA = registry("node-a");
        nodeA.tryAcquire(TASK, Duration.ofSeconds(30));
        int before = store.writes.get();

        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.SIGNALLED, nodeA.requestCancel(TASK));
        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.SIGNALLED, nodeA.requestCancel(TASK));
        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.SIGNALLED, nodeA.requestCancel(TASK));

        assertEquals(before + 1, store.writes.get());
    }

    @Test
    @DisplayName("an owner that lost its lease cannot renew or delete the new owner's lease")
    void staleOwnerCannotDisturbTakeover() {
        TestRegistry nodeA = registry("node-a");
        TestRegistry nodeB = registry("node-b");
        ProtocolTaskLease stale = nodeA.tryAcquire(TASK, Duration.ofSeconds(30)).orElseThrow();

        clock.advance(Duration.ofSeconds(31));
        ProtocolTaskLease fresh = nodeB.tryAcquire(TASK, Duration.ofSeconds(30)).orElseThrow();

        assertFalse(nodeA.renew(stale, Duration.ofSeconds(30)), "a lost lease is not extendable");
        nodeA.release(stale);

        ProtocolTaskLease seen = nodeB.find(TASK).orElse(null);
        assertNotNull(seen, "the takeover must survive the former owner's release");
        assertEquals(fresh.leaseId(), seen.leaseId());
    }

    @Test
    @DisplayName("releasing a lease leaves no row behind")
    void releaseRemovesRow() {
        TestRegistry nodeA = registry("node-a");
        ProtocolTaskLease lease = nodeA.tryAcquire(TASK, Duration.ofSeconds(30)).orElseThrow();

        nodeA.release(lease);

        assertTrue(nodeA.find(TASK).isEmpty());
        assertFalse(nodeA.isCancelled(TASK));
        assertFalse(store.load(TASK).isPresent());
    }

    @Test
    @DisplayName("an unclaimed intent stops being readable after its deadline")
    void expiredIntentIsInvisible() {
        TestRegistry nodeA = registry("node-a");
        nodeA.requestCancel(TASK);

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        assertFalse(nodeA.isCancelled(TASK));
    }

    private TestRegistry registry(String owner) {
        return new TestRegistry(store, clock, owner);
    }

    /** Minimal CAS backend: enough to exercise the fencing rules without infrastructure. */
    private static final class MemStore implements ProtocolTaskRunStore {

        private final Map<String, ProtocolTaskRunEntry> rows = new ConcurrentHashMap<>();
        private final AtomicInteger writes = new AtomicInteger();
        private final List<String> notified = new CopyOnWriteArrayList<>();

        @Override
        public Optional<ProtocolTaskRunEntry> load(String key) {
            return Optional.ofNullable(rows.get(key));
        }

        @Override
        public synchronized boolean compareAndSet(
                String key, ProtocolTaskRunEntry expected, ProtocolTaskRunEntry next) {
            if (!Objects.equals(rows.get(key), expected)) {
                return false;
            }
            if (next == null) {
                rows.remove(key);
            } else {
                rows.put(key, next);
            }
            writes.incrementAndGet();
            return true;
        }

        @Override
        public void notifyOwner(String key, ProtocolTaskRunEntry current) {
            notified.add(current.ownerId());
        }
    }

    /** Concrete registry; the only thing a deployment supplies is the store plus an owner id. */
    private static final class TestRegistry extends AbstractProtocolTaskRunRegistry {

        private final String owner;

        TestRegistry(ProtocolTaskRunStore store, Clock clock, String owner) {
            super(store, clock, Duration.ofMinutes(5));
            this.owner = owner;
        }

        @Override
        protected String ownerId() {
            return owner;
        }
    }

    /** Manually advanced clock so expiry is deterministic. */
    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration amount) {
            now = now.plus(amount);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
