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
package io.agentscope.harness.agent.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Records, consumes and prunes cancel intents, including across a shared store. */
class CancelIntentStoreTest {

    private static final String GATE = "session-1";

    @Test
    @DisplayName("a session-scoped intent matches any run, a run-scoped one only its own")
    void intentFencing() {
        CancelIntent any = CancelIntent.sessionScoped("user-stop", Duration.ofMinutes(1));
        assertTrue(any.matches(null));
        assertTrue(any.matches("run-1"));

        CancelIntent fenced = CancelIntent.runScoped("run-1", "user-stop", Duration.ofMinutes(1));
        assertTrue(fenced.matches("run-1"));
        assertFalse(fenced.matches("run-2"));
        assertFalse(fenced.matches(null));
    }

    @Test
    @DisplayName("an expired intent reads as absent")
    void expiredIntentIsNotVisible() {
        CancelIntent expired =
                new CancelIntent(
                        null,
                        "test",
                        Instant.now().minusSeconds(120),
                        Instant.now().minusSeconds(1));
        assertTrue(expired.isExpired(Instant.now()));

        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, expired).block();
        assertTrue(store.find(GATE).block().isEmpty());
    }

    @Test
    @DisplayName("in-memory store records, reads and clears")
    void inMemoryRoundTrip() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        CancelIntent intent = CancelIntent.runScoped("run-7", "stop", Duration.ofMinutes(1));

        store.request(GATE, intent).block();
        CancelIntent found = store.find(GATE).block().orElseThrow();
        assertEquals("run-7", found.runId());
        assertEquals("stop", found.source());

        store.clear(GATE).block();
        assertTrue(store.find(GATE).block().isEmpty());
    }

    @Test
    @DisplayName("a full in-memory store evicts only the oldest pending intent")
    void inMemoryCapacityEvictsOldestPendingIntent() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore(3);
        Instant base = Instant.now();

        store.request("oldest", intentAt("oldest", base)).block();
        store.request("middle", intentAt("middle", base.plusSeconds(1))).block();
        store.request("newest", intentAt("newest", base.plusSeconds(2))).block();
        store.request("active", intentAt("active", base.plusSeconds(3))).block();

        assertTrue(store.find("oldest").block().isEmpty());
        assertTrue(store.find("middle").block().isPresent());
        assertTrue(store.find("newest").block().isPresent());
        assertTrue(
                store.find("active").block().isPresent(),
                "the new live cancellation must survive capacity enforcement");
    }

    @Test
    @DisplayName("capacity eviction drops consumed evidence before live intents")
    void inMemoryCapacityDropsConsumedBeforeLiveIntents() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore(2);
        Instant base = Instant.now();

        store.request("live", intentAt("live", base)).block();
        store.request("consumed", intentAt("consumed", base.plusSeconds(1))).block();
        store.markConsumed("consumed", base.plusSeconds(2)).block();
        store.request("active", intentAt("active", base.plusSeconds(3))).block();

        assertTrue(store.find("live").block().isPresent());
        assertTrue(store.find("consumed").block().isEmpty());
        assertTrue(store.find("active").block().isPresent());
    }

    @Test
    @DisplayName("marking an intent consumed leaves evidence without disturbing the request")
    void consumeMarksEvidence() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        CancelIntent intent = CancelIntent.runScoped("run-3", "stop", Duration.ofMinutes(5));
        store.request(GATE, intent).block();

        assertFalse(store.find(GATE).block().orElseThrow().isConsumed());
        store.markConsumed(GATE, Instant.now()).block();

        CancelIntent consumed = store.find(GATE).block().orElseThrow();
        assertTrue(consumed.isConsumed());
        assertEquals(intent.requestedAt().toEpochMilli(), consumed.requestedAt().toEpochMilli());
        assertEquals("run-3", consumed.runId());
    }

    @Test
    @DisplayName("a shared store records consumption across instances")
    void storeBackedConsumeIsVisibleToOthers() {
        FakeVersionedStore backing = new FakeVersionedStore();
        StoreBackedCancelIntentStore writer = new StoreBackedCancelIntentStore(backing);
        StoreBackedCancelIntentStore reader = new StoreBackedCancelIntentStore(backing);

        writer.request(GATE, CancelIntent.sessionScoped("stop", Duration.ofMinutes(5))).block();
        writer.markConsumed(GATE, Instant.now()).block();

        assertTrue(reader.find(GATE).block().orElseThrow().isConsumed());
    }

    @Test
    @DisplayName("consuming a missing intent is a no-op, not an error")
    void consumeWithoutIntentIsNoOp() {
        StoreBackedCancelIntentStore store =
                new StoreBackedCancelIntentStore(new FakeVersionedStore());
        store.markConsumed(GATE, Instant.now()).block();
        assertTrue(store.find(GATE).block().isEmpty());
    }

    @Test
    @DisplayName("only expired intents are pruned; live ones survive")
    void pruneRemovesOnlyExpired() {
        StoreBackedCancelIntentStore store =
                new StoreBackedCancelIntentStore(new FakeVersionedStore());

        store.request(GATE, CancelIntent.sessionScoped("stop", Duration.ofMinutes(5))).block();
        store.request(
                        "session-expired",
                        new CancelIntent(
                                null,
                                "stop",
                                Instant.now().minusSeconds(600),
                                Instant.now().minusSeconds(1)))
                .block();

        assertEquals(1, store.pruneExpired(100));
        assertTrue(store.find(GATE).block().isPresent());
        assertTrue(store.find("session-expired").block().isEmpty());
    }

    @Test
    @DisplayName("shared store keeps the intent visible to every instance")
    void storeBackedRoundTrip() {
        FakeVersionedStore backing = new FakeVersionedStore();
        StoreBackedCancelIntentStore writer = new StoreBackedCancelIntentStore(backing);
        StoreBackedCancelIntentStore reader = new StoreBackedCancelIntentStore(backing);

        writer.request(GATE, CancelIntent.runScoped("run-9", "stop", Duration.ofMinutes(5)))
                .block();

        Optional<CancelIntent> seen = reader.find(GATE).block();
        assertTrue(seen.isPresent());
        assertEquals("run-9", seen.get().runId());

        reader.clear(GATE).block();
        assertTrue(writer.find(GATE).block().isEmpty());
    }

    @Test
    @DisplayName("re-recording the same decision keeps the first request time")
    void repeatedRequestIsIdempotent() {
        FakeVersionedStore backing = new FakeVersionedStore();
        StoreBackedCancelIntentStore store = new StoreBackedCancelIntentStore(backing);

        CancelIntent first = CancelIntent.runScoped("run-1", "stop", Duration.ofMinutes(5));
        store.request(GATE, first).block();
        store.request(GATE, CancelIntent.runScoped("run-1", "stop", Duration.ofMinutes(5))).block();

        CancelIntent stored = store.find(GATE).block().orElseThrow();
        assertEquals(first.requestedAt().toEpochMilli(), stored.requestedAt().toEpochMilli());
        assertEquals(1L, backing.writes());
    }

    @Test
    @DisplayName("clearing at turn start drops an intent from an earlier turn")
    void clearBeforeDropsOlderIntent() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        Instant fence = Instant.now();
        store.request(
                        GATE,
                        new CancelIntent(
                                null, "old-stop", fence.minusSeconds(60), fence.plusSeconds(300)))
                .block();

        store.clearBefore(GATE, fence).block();

        assertTrue(store.find(GATE).block().isEmpty());
    }

    @Test
    @DisplayName("clearing at turn start keeps a stop that arrived after the turn began")
    void clearBeforeKeepsNewerIntent() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        Instant fence = Instant.now().minusSeconds(1);
        store.request(GATE, CancelIntent.sessionScoped("racing-stop", Duration.ofMinutes(5)))
                .block();

        store.clearBefore(GATE, fence).block();

        assertTrue(
                store.find(GATE).block().isPresent(),
                "a stop issued after the turn started is aimed at that turn and must not be"
                        + " erased");
    }

    @Test
    @DisplayName("the same fence holds on a shared store")
    void clearBeforeIsFencedOnSharedStore() {
        StoreBackedCancelIntentStore store =
                new StoreBackedCancelIntentStore(new FakeVersionedStore());
        Instant fence = Instant.now();

        store.request(
                        GATE,
                        new CancelIntent(
                                null, "old-stop", fence.minusSeconds(60), fence.plusSeconds(300)))
                .block();
        store.clearBefore(GATE, fence).block();
        assertTrue(store.find(GATE).block().isEmpty());

        store.request(GATE, CancelIntent.sessionScoped("new-stop", Duration.ofMinutes(5))).block();
        store.clearBefore(GATE, fence).block();
        assertTrue(store.find(GATE).block().isPresent());
    }

    @Test
    @DisplayName("a stop filed in the same millisecond as the fence survives")
    void sameMillisecondStopSurvives() {
        StoreBackedCancelIntentStore store =
                new StoreBackedCancelIntentStore(new FakeVersionedStore());
        Instant start = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        // The fence carries sub-millisecond digits; the stored timestamp cannot.
        Instant fence = start.plusNanos(500_000);

        store.request(GATE, new CancelIntent(null, "racing-stop", start, start.plusSeconds(300)))
                .block();
        store.clearBefore(GATE, fence).block();

        assertTrue(
                store.find(GATE).block().isPresent(),
                "truncating the stored time must not make a same-millisecond stop look older than"
                        + " the turn");
    }

    @Test
    @DisplayName("an unfenced clear drops whatever is recorded")
    void unfencedClearDropsEverything() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, CancelIntent.sessionScoped("stop", Duration.ofMinutes(5))).block();

        store.clear(GATE).block();

        assertTrue(store.find(GATE).block().isEmpty());
    }

    @Test
    void nonAtomicStoreIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new StoreBackedCancelIntentStore(new NonAtomicStore()));
    }

    @Test
    void exhaustedCompareAndSetFailsInsteadOfOverwriting() {
        AlwaysConflictingStore backing = new AlwaysConflictingStore();
        StoreBackedCancelIntentStore store = new StoreBackedCancelIntentStore(backing);

        assertThrows(
                IllegalStateException.class,
                () ->
                        store.request(
                                        GATE,
                                        CancelIntent.sessionScoped("stop", Duration.ofMinutes(5)))
                                .block());
        assertEquals(0, backing.unconditionalWrites.get());
    }

    @Test
    void pruneCannotDeleteAnIntentWrittenWhileItWasReading() throws Exception {
        StaleReadStore backing = new StaleReadStore();
        StoreBackedCancelIntentStore store = new StoreBackedCancelIntentStore(backing);
        store.request(GATE, CancelIntent.sessionScoped("new-stop", Duration.ofMinutes(5))).block();
        backing.plantStaleRead();

        store.pruneExpired(10);
        Optional<CancelIntent> seen = store.find(GATE).block();
        assertTrue(seen.isPresent());
        assertEquals("new-stop", seen.orElseThrow().source());
    }

    private static CancelIntent intentAt(String source, Instant requestedAt) {
        return new CancelIntent(null, source, requestedAt, requestedAt.plusSeconds(3_600));
    }

    private static final class NonAtomicStore implements BaseStore {

        private final Map<String, StoreItem> items = new HashMap<>();

        @Override
        public StoreItem get(List<String> namespace, String key) {
            return items.get(key);
        }

        @Override
        public void put(List<String> namespace, String key, Map<String, Object> value) {
            items.put(key, new StoreItem(key, value, 0L));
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

    private static final class AlwaysConflictingStore implements BaseStore {

        private final AtomicInteger unconditionalWrites = new AtomicInteger();

        @Override
        public boolean supportsAtomicJournalStorage() {
            return true;
        }

        @Override
        public StoreItem get(List<String> namespace, String key) {
            return null;
        }

        @Override
        public void put(List<String> namespace, String key, Map<String, Object> value) {
            unconditionalWrites.incrementAndGet();
        }

        @Override
        public boolean putIfVersion(
                List<String> namespace,
                String key,
                Map<String, Object> value,
                long expectedVersion) {
            return false;
        }

        @Override
        public List<StoreItem> search(List<String> namespace, int limit, int offset) {
            return List.of();
        }

        @Override
        public void delete(List<String> namespace, String key) {
            // No-op.
        }
    }

    private static final class StaleReadStore extends InMemoryStore {

        private StoreItem staleRead;

        void plantStaleRead() {
            List<String> namespace = List.of("coordination", "cancel");
            String key = StoreBackedCancelIntentStore.keyOf(GATE);
            staleRead =
                    new StoreItem(
                            StoreBackedCancelIntentStore.keyOf(GATE),
                            Map.of(),
                            super.get(namespace, key).version() + 100);
        }

        @Override
        public boolean deleteIfVersion(List<String> namespace, String key, long expectedVersion) {
            // Model a stale writer that still calls the legacy-style delete.
            return false;
        }

        @Override
        public List<StoreItem> search(List<String> namespace, int limit, int offset) {
            if (staleRead != null) {
                StoreItem stale = staleRead;
                staleRead = null;
                return List.of(stale);
            }
            return super.search(namespace, limit, offset);
        }
    }
}
