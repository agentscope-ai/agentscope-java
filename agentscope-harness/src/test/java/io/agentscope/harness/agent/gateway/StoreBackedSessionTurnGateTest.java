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
package io.agentscope.harness.agent.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Two gate instances over one store stand in for two replicas of the same gateway. */
class StoreBackedSessionTurnGateTest {

    private static final String KEY = "web|r:room-1";

    private static StoreBackedSessionTurnGate gate(BaseStore store) {
        return new StoreBackedSessionTurnGate(
                store, Duration.ofSeconds(5), Duration.ofMillis(150), Duration.ofMillis(10));
    }

    @Test
    @DisplayName("a lease taken by one replica keeps the other out")
    void acquireIsExclusiveAcrossReplicas() throws Exception {
        InMemoryStore store = new InMemoryStore();
        StoreBackedSessionTurnGate first = gate(store);
        StoreBackedSessionTurnGate second = gate(store);

        TurnLease lease = first.acquire(KEY);
        try {
            assertThrows(
                    TurnBusyException.class,
                    () -> second.acquire(KEY),
                    "a second replica must not start the same session");
        } finally {
            lease.close();
        }
    }

    @Test
    @DisplayName("releasing the turn lets the other replica in")
    void releaseHandsOverTheSlot() throws Exception {
        InMemoryStore store = new InMemoryStore();
        StoreBackedSessionTurnGate first = gate(store);
        StoreBackedSessionTurnGate second = gate(store);

        first.acquire(KEY).close();
        StoreItem tombstone =
                store.get(
                        StoreBackedSessionTurnGate.NAMESPACE,
                        StoreBackedSessionTurnGate.keyOf(KEY));
        assertTrue(tombstone != null, "release must write a fenced tombstone, not blind-delete");
        TurnLease lease = second.acquire(KEY);

        assertTrue(second.isRunning(KEY));
        lease.close();
    }

    @Test
    @DisplayName("a late renewal cannot revive a released lease")
    void lateRenewalCannotReviveReleasedLease() throws Exception {
        InMemoryStore store = new InMemoryStore();
        StoreBackedSessionTurnGate gate = gate(store);
        TurnLease lease = gate.acquire(KEY);
        StoreItem current =
                store.get(
                        StoreBackedSessionTurnGate.NAMESPACE,
                        StoreBackedSessionTurnGate.keyOf(KEY));
        assertNotNull(current);
        String leaseId = (String) current.value().get("leaseId");
        long acquiredAt = ((Number) current.value().get("acquiredAt")).longValue();

        try {
            lease.close();
            gate.renew(KEY, leaseId, acquiredAt);

            assertFalse(
                    gate.isRunning(KEY),
                    "a heartbeat that arrives after release must not publish a new lease");
        } finally {
            gate.close();
        }
    }

    @Test
    @DisplayName("a stalled release cannot delete the successor's lease")
    void stalledReleaseCannotDeleteSuccessor() throws Exception {
        InMemoryStore delegate = new InMemoryStore();
        TakeoverOnReadStore store = new TakeoverOnReadStore(delegate);
        StoreBackedSessionTurnGate first =
                new StoreBackedSessionTurnGate(
                        store,
                        Duration.ofSeconds(30),
                        Duration.ofMillis(100),
                        Duration.ofMillis(10));
        StoreBackedSessionTurnGate second =
                new StoreBackedSessionTurnGate(
                        delegate,
                        Duration.ofSeconds(30),
                        Duration.ofMillis(100),
                        Duration.ofMillis(10));

        TurnLease original = first.acquire(KEY);
        StoreItem current =
                delegate.get(
                        StoreBackedSessionTurnGate.NAMESPACE,
                        StoreBackedSessionTurnGate.keyOf(KEY));
        assertNotNull(current);
        Map<String, Object> expired = new HashMap<>(current.value());
        expired.put("expiresAt", System.currentTimeMillis() - 1);
        delegate.put(
                StoreBackedSessionTurnGate.NAMESPACE,
                StoreBackedSessionTurnGate.keyOf(KEY),
                expired);

        AtomicReference<TurnLease> successor = new AtomicReference<>();
        store.takeoverBeforeNextRead(
                () -> {
                    try {
                        successor.set(second.acquire(KEY));
                    } catch (TurnBusyException e) {
                        throw new IllegalStateException(e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                });

        original.close();

        assertTrue(
                successor.get() != null, "the successor should acquire while release is stalled");
        assertTrue(second.isRunning(KEY), "the stalled release must not delete the successor");
        successor.get().close();
        first.close();
        second.close();
    }

    @Test
    @DisplayName("an expired lease can be taken over, so a crashed instance recovers")
    void expiredLeaseIsTakenOver() throws Exception {
        InMemoryStore store = new InMemoryStore();
        long past = System.currentTimeMillis() - 5_000;
        Map<String, Object> deadRow = new HashMap<>();
        deadRow.put("owner", "ghost");
        deadRow.put("leaseId", "ghost-lease");
        deadRow.put("acquiredAt", past);
        deadRow.put("expiresAt", past);
        store.put(
                StoreBackedSessionTurnGate.NAMESPACE,
                StoreBackedSessionTurnGate.keyOf(KEY),
                deadRow);

        StoreBackedSessionTurnGate gate = gate(store);
        assertFalse(gate.isRunning(KEY), "an expired row means the owner is gone");

        TurnLease lease = gate.acquire(KEY);
        assertTrue(gate.isRunning(KEY));
        lease.close();
    }

    @Test
    @DisplayName("isRunning follows the lease and ignores expired rows")
    void isRunningTracksLease() throws Exception {
        InMemoryStore store = new InMemoryStore();
        StoreBackedSessionTurnGate gate = gate(store);

        assertFalse(gate.isRunning(KEY));
        TurnLease lease = gate.acquire(KEY);
        assertTrue(gate.isRunning(KEY));
        lease.close();
        assertFalse(gate.isRunning(KEY), "a released slot must not read as running");
    }

    @Test
    @DisplayName("a lease longer than its TTL survives on the heartbeat")
    void heartbeatKeepsLongTurnAlive() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ManualHeartbeat heartbeat = new ManualHeartbeat();
        StoreBackedSessionTurnGate holder =
                new StoreBackedSessionTurnGate(
                        store,
                        Duration.ofMillis(300),
                        Duration.ofMillis(100),
                        Duration.ofMillis(10),
                        clock,
                        heartbeat.executor());
        StoreBackedSessionTurnGate rival =
                new StoreBackedSessionTurnGate(
                        store,
                        Duration.ofMillis(300),
                        Duration.ofMillis(150),
                        Duration.ofMillis(10),
                        clock,
                        new ManualHeartbeat().executor());

        TurnLease lease = holder.acquire(KEY);
        try {
            clock.advance(Duration.ofMillis(200));
            heartbeat.runRenewal();
            clock.advance(Duration.ofMillis(200));

            assertTrue(holder.isRunning(KEY), "the heartbeat must keep renewing the lease");
            assertThrows(TurnBusyException.class, () -> rival.acquire(KEY));
        } finally {
            lease.close();
            holder.close();
        }
    }

    @Test
    @DisplayName("a takeover stops the heartbeat instead of leaving a no-op renewal scheduled")
    void takeoverStopsHeartbeat() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ManualHeartbeat heartbeat = new ManualHeartbeat();
        StoreBackedSessionTurnGate holder =
                new StoreBackedSessionTurnGate(
                        store,
                        Duration.ofMillis(300),
                        Duration.ofMillis(100),
                        Duration.ofMillis(10),
                        clock,
                        heartbeat.executor());

        TurnLease lease = holder.acquire(KEY);
        try {
            Map<String, Object> successor = new HashMap<>();
            successor.put("owner", "successor");
            successor.put("leaseId", "successor-lease");
            successor.put("acquiredAt", clock.millis());
            successor.put("expiresAt", clock.millis() + 5_000);
            store.put(
                    StoreBackedSessionTurnGate.NAMESPACE,
                    StoreBackedSessionTurnGate.keyOf(KEY),
                    successor);

            heartbeat.runRenewal();

            verify(heartbeat.future()).cancel(false);
            StoreItem current =
                    store.get(
                            StoreBackedSessionTurnGate.NAMESPACE,
                            StoreBackedSessionTurnGate.keyOf(KEY));
            assertEquals(
                    "successor-lease",
                    current.value().get("leaseId"),
                    "renewal must not overwrite the successor's lease");
        } finally {
            lease.close();
            holder.close();
        }
    }

    @Test
    @DisplayName("the store key carries no separators from the gate key")
    void storeKeyIsEncoded() {
        String encoded = StoreBackedSessionTurnGate.keyOf("web|r:room/1|t:thread");

        assertFalse(encoded.contains("|"), "a pipe would survive as part of a path segment");
        assertFalse(encoded.contains("/"), "a slash would split the key into nested paths");
        assertFalse(
                encoded.contains(":"), "a colon is a reserved prefix character on some backends");
    }

    @Test
    @DisplayName("the gate reports itself as cluster-wide")
    void isDistributed() {
        assertTrue(gate(new InMemoryStore()).isDistributed());
    }

    @Test
    @DisplayName("a store without compare-and-set is refused at construction")
    void nonAtomicStoreIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new StoreBackedSessionTurnGate(new NonAtomicStore()),
                "a gate that cannot compare-and-set would let two replicas run one session");
    }

    /** Minimal store with no CAS support: enough to show the guard fires. */
    private static final class NonAtomicStore implements BaseStore {

        private final Map<String, StoreItem> items = new HashMap<>();

        @Override
        public StoreItem get(List<String> namespace, String key) {
            return items.get(key);
        }

        @Override
        public void put(List<String> namespace, String key, Map<String, Object> value) {
            items.put(key, new StoreItem(key, value, 1L));
        }

        @Override
        public List<StoreItem> search(List<String> namespace, int limit, int offset) {
            return List.copyOf(items.values());
        }

        @Override
        public void delete(List<String> namespace, String key) {
            items.remove(key);
        }
    }

    private static final class MutableClock extends Clock {

        private Instant now;
        private final ZoneId zone;

        private MutableClock(Instant now) {
            this(now, ZoneOffset.UTC);
        }

        private MutableClock(Instant now, ZoneId zone) {
            this.now = now;
            this.zone = zone;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Captures the scheduled renewal so tests can run it without waiting on wall-clock time. */
    private static final class ManualHeartbeat {

        private final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        private final ScheduledFuture<?> future = mock(ScheduledFuture.class);
        private final AtomicReference<Runnable> renewal = new AtomicReference<>();

        private ManualHeartbeat() {
            when(executor.scheduleWithFixedDelay(
                            any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS)))
                    .thenAnswer(
                            invocation -> {
                                renewal.set(invocation.getArgument(0));
                                return future;
                            });
        }

        private ScheduledExecutorService executor() {
            return executor;
        }

        private ScheduledFuture<?> future() {
            return future;
        }

        private void runRenewal() {
            assertNotNull(renewal.get(), "heartbeat was never scheduled");
            renewal.get().run();
        }
    }

    /** Runs a successor acquisition after a release read but before its CAS write. */
    private static final class TakeoverOnReadStore implements BaseStore {

        private final InMemoryStore delegate;
        private final AtomicReference<Runnable> takeover = new AtomicReference<>();

        private TakeoverOnReadStore(InMemoryStore delegate) {
            this.delegate = delegate;
        }

        void takeoverBeforeNextRead(Runnable action) {
            takeover.set(action);
        }

        @Override
        public boolean supportsAtomicJournalStorage() {
            return true;
        }

        @Override
        public StoreItem get(List<String> namespace, String key) {
            StoreItem item = delegate.get(namespace, key);
            if (StoreBackedSessionTurnGate.NAMESPACE.equals(namespace)
                    && StoreBackedSessionTurnGate.keyOf(KEY).equals(key)) {
                Runnable action = takeover.getAndSet(null);
                if (action != null) {
                    action.run();
                }
            }
            return item;
        }

        @Override
        public void put(List<String> namespace, String key, Map<String, Object> value) {
            delegate.put(namespace, key, value);
        }

        @Override
        public boolean putIfVersion(
                List<String> namespace,
                String key,
                Map<String, Object> value,
                long expectedVersion) {
            return delegate.putIfVersion(namespace, key, value, expectedVersion);
        }

        @Override
        public List<StoreItem> search(List<String> namespace, int limit, int offset) {
            return delegate.search(namespace, limit, offset);
        }

        @Override
        public void delete(List<String> namespace, String key) {
            delegate.delete(namespace, key);
        }
    }
}
