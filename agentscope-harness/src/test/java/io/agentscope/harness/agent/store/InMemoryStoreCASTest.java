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
package io.agentscope.harness.agent.store;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * CAS semantics for {@link InMemoryStore#putIfVersion}: create-if-absent, version bump on success,
 * mismatch on stale version, and atomicity under concurrent writers.
 */
class InMemoryStoreCASTest {

    private static final List<String> NS = List.of("test");

    @Test
    void putIfVersionZero_succeedsWhenAbsent_failsWhenPresent() {
        InMemoryStore store = new InMemoryStore();

        assertTrue(store.putIfVersion(NS, "k", Map.of("v", 1), 0L));
        StoreItem first = store.get(NS, "k");
        assertNotNull(first);
        assertEquals(1L, first.version());

        // Second create attempt must fail — key exists.
        assertFalse(store.putIfVersion(NS, "k", Map.of("v", 2), 0L));
        assertEquals(1, store.get(NS, "k").value().get("v"));
    }

    @Test
    void putIfVersion_bumpsVersionOnSuccess() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("v", 1));
        StoreItem v1 = store.get(NS, "k");
        assertEquals(1L, v1.version());

        assertTrue(store.putIfVersion(NS, "k", Map.of("v", 2), v1.version()));
        assertEquals(2L, store.get(NS, "k").version());

        // Re-using the stale version must fail.
        assertFalse(store.putIfVersion(NS, "k", Map.of("v", 3), v1.version()));
        assertEquals(2, store.get(NS, "k").value().get("v"));
    }

    @Test
    void changesToInputMapCannotBypassVersioning() {
        InMemoryStore store = new InMemoryStore();
        Map<String, Object> input = new LinkedHashMap<>(Map.of("count", 1));
        store.put(NS, "k", input);
        input.put("count", 2);

        assertEquals(1, store.get(NS, "k").value().get("count"));
        assertEquals(1L, store.get(NS, "k").version());

        assertTrue(store.putIfVersion(NS, "k", input, 1L));
        input.put("count", 3);
        assertEquals(2, store.get(NS, "k").value().get("count"));
        assertEquals(2L, store.get(NS, "k").version());
    }

    @Test
    void readSnapshotsDoNotLeakUncommittedChanges() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", new LinkedHashMap<>(Map.of("count", 1)));

        StoreItem pending = store.get(NS, "k");
        pending.value().put("count", 2);
        assertEquals(1, store.get(NS, "k").value().get("count"));

        StoreItem searched = store.search(NS, 10, 0).get(0);
        searched.value().put("count", 3);
        StoreItem batched = store.getMany(NS, List.of("k")).get(0);
        batched.value().put("count", 4);
        assertEquals(1, store.get(NS, "k").value().get("count"));
        assertEquals(1L, store.get(NS, "k").version());

        // Only the explicit CAS commits the caller's proposed update.
        assertTrue(store.putIfVersion(NS, "k", pending.value(), pending.version()));
        assertFalse(store.putIfVersion(NS, "k", searched.value(), searched.version()));
        assertEquals(2, store.get(NS, "k").value().get("count"));
        assertEquals(2L, store.get(NS, "k").version());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nestedMapAndListValuesAreDetachedOnWriteAndRead() {
        InMemoryStore store = new InMemoryStore();
        List<Object> messages = new ArrayList<>(List.of("original"));
        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("messages", messages);
        memory.put("optional", null);
        store.put(NS, "k", Map.of("memory", memory));

        messages.add("external change");
        memory.put("optional", "external change");
        Map<String, Object> snapshot =
                (Map<String, Object>) store.get(NS, "k").value().get("memory");
        assertEquals(List.of("original"), snapshot.get("messages"));
        assertNull(snapshot.get("optional"));
        assertTrue(snapshot.containsKey("optional"));

        ((List<Object>) snapshot.get("messages")).add("pending change");
        snapshot.put("optional", "pending change");
        Map<String, Object> persisted =
                (Map<String, Object>) store.get(NS, "k").value().get("memory");
        assertEquals(List.of("original"), persisted.get("messages"));
        assertNull(persisted.get("optional"));
        assertEquals(1L, store.get(NS, "k").version());
    }

    private static Map<String, Object> onTraversal(Runnable action) {
        return new AbstractMap<>() {
            @Override
            public Set<Entry<String, Object>> entrySet() {
                action.run();
                return Map.<String, Object>of("count", 3).entrySet();
            }
        };
    }

    @Test
    void reentrantCopyCannotCommitTwoWritesAtTheSameVersion() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("count", 1));
        Map<String, Object> input =
                onTraversal(() -> assertTrue(store.putIfVersion(NS, "k", Map.of("count", 2), 1)));

        assertFalse(store.putIfVersion(NS, "k", input, 1));
        assertEquals(2, store.get(NS, "k").value().get("count"));
        assertEquals(2L, store.get(NS, "k").version());
    }

    @Test
    void copyingInputDoesNotBlockAnotherWriterToTheSameKey() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("count", 1));
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            // Wait for a competing write during traversal, with a timeout to avoid a stuck test.
            Map<String, Object> input =
                    onTraversal(
                            () -> {
                                var write =
                                        writer.submit(() -> store.put(NS, "k", Map.of("count", 2)));
                                assertDoesNotThrow(() -> write.get(5, TimeUnit.SECONDS));
                            });
            assertFalse(store.putIfVersion(NS, "k", input, 1));
            assertEquals(2, store.get(NS, "k").value().get("count"));
            store.put(NS, "k", input);
            assertEquals(4L, store.get(NS, "k").version());
        } finally {
            writer.shutdownNow();
        }
    }

    @Test
    void inputCannotKeepAWriteCallbackAfterPublication() {
        class RetainingMap extends LinkedHashMap<String, Object> {
            BiConsumer<? super String, ? super Object> retained;

            @Override
            public void forEach(BiConsumer<? super String, ? super Object> action) {
                retained = action;
                super.forEach(action);
            }
        }
        InMemoryStore store = new InMemoryStore();
        RetainingMap input = new RetainingMap();
        input.put("count", 1);
        store.put(NS, "k", input);
        if (input.retained != null) {
            input.retained.accept("late", 2);
        }
        assertEquals(Map.of("count", 1), store.get(NS, "k").value());
        assertEquals(1L, store.get(NS, "k").version());
    }

    @Test
    void staleCasDoesNotTraverseInput() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("count", 1));
        Map<String, Object> input =
                onTraversal(
                        () -> {
                            throw new AssertionError("stale CAS traversed input");
                        });
        assertFalse(store.putIfVersion(NS, "k", input, 0));
    }

    @Test
    void preservesCyclesBetweenMapsAndLists() {
        InMemoryStore store = new InMemoryStore();
        Map<String, Object> root = new LinkedHashMap<>();
        List<Object> child = new ArrayList<>();
        root.put("self", root);
        root.put("child", child);
        child.add(root);
        child.add(child);
        store.put(NS, "k", root);
        Map<String, Object> copy = store.get(NS, "k").value();
        assertNotSame(root, copy);
        assertSame(copy, copy.get("self"));
        List<?> copiedChild = (List<?>) copy.get("child");
        assertNotSame(child, copiedChild);
        assertSame(copy, copiedChild.get(0));
        assertSame(copiedChild, copiedChild.get(1));

        assertNotSame(copy, store.get(NS, "k").value());
    }

    @Test
    void sharedListsAreCopiedOnlyOncePerItem() {
        InMemoryStore store = new InMemoryStore();
        Object shared = List.of(1);
        for (int i = 0; i < 15; i++) {
            shared = List.of(shared, shared);
        }
        store.put(NS, "k", Map.of("shared", shared));

        Object copiedShared = store.get(NS, "k").value().get("shared");
        for (int i = 0; i < 15; i++) {
            List<?> layer = (List<?>) copiedShared;
            assertSame(layer.get(0), layer.get(1));
            copiedShared = layer.get(0);
        }
        assertEquals(List.of(1), copiedShared);
    }

    @Test
    void deeplyNestedListsCanBeCopiedWithoutRecursion() {
        InMemoryStore store = new InMemoryStore();
        Object value = "bottom";
        for (int i = 0; i < 10_000; i++) {
            value = List.of(value);
        }
        store.put(NS, "k", Map.of("nested", value));
        Object copy = store.get(NS, "k").value().get("nested");
        for (int i = 0; i < 10_000; i++) {
            copy = ((List<?>) copy).get(0);
        }
        assertEquals("bottom", copy);
    }

    @Test
    void specialMapLookupSemanticsAreNotLost() {
        InMemoryStore store = new InMemoryStore();
        String first = new String("same");
        String second = new String("same");
        Map<String, Object> identity = new IdentityHashMap<>();
        identity.put(first, 1);
        identity.put(second, 2);
        Map<String, Object> sorted = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        sorted.put("NAME", "value");
        store.put(NS, "k", Map.of("identity", identity, "sorted", sorted));

        Map<?, ?> result = (Map<?, ?>) store.get(NS, "k").value().get("identity");
        assertEquals(2, result.size());
        assertEquals(1, result.get(first));
        assertEquals(2, result.get(second));
        Map<?, ?> sortedResult = (Map<?, ?>) store.get(NS, "k").value().get("sorted");
        assertEquals("value", sortedResult.get("name"));
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, List<String>> child(StoreItem item) {
        return (Map<Object, List<String>>) item.value().get("child");
    }

    @Test
    void nestedIntegerAndStringKeysKeepSeparateSnapshots() {
        InMemoryStore store = new InMemoryStore();
        List<String> number = new ArrayList<>(List.of("number"));
        List<String> text = new ArrayList<>(List.of("text"));
        store.put(NS, "a", Map.of());
        store.put(NS, "k", Map.of("child", Map.of(7, number, "7", text)));
        number.clear();
        text.clear();

        StoreItem pending = store.get(NS, "k");
        assertEquals(1L, pending.version());
        assertEquals(Map.of(7, List.of("number"), "7", List.of("text")), child(pending));
        child(pending).get(7).add("update");

        StoreItem page = store.search(NS, 1, 1).get(0);
        assertEquals("k", page.key());
        assertEquals(1L, page.version());
        assertEquals(List.of("number"), child(page).get(7));
        child(page).get("7").clear();
        assertEquals(List.of("text"), child(store.get(NS, "k")).get("7"));

        assertTrue(store.putIfVersion(NS, "k", pending.value(), pending.version()));
        child(pending).get(7).clear();
        assertFalse(store.putIfVersion(NS, "k", page.value(), page.version()));
        List<StoreItem> batch = store.getMany(NS, List.of("k", "k"));
        child(batch.get(0)).get(7).clear();
        child(batch.get(0)).get("7").clear();
        for (StoreItem item : List.of(batch.get(1), store.get(NS, "k"))) {
            assertEquals(2L, item.version());
            assertEquals(Map.of(7, List.of("number", "update"), "7", List.of("text")), child(item));
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void onlyRootKeysMustBeStringsOrNull() {
        InMemoryStore store = new InMemoryStore();
        Map<String, Object> invalid = (Map) Map.of(7, "seven");
        assertThrows(IllegalArgumentException.class, () -> store.put(NS, "k", invalid));
        assertNull(store.get(NS, "k"));

        Map<Object, Object> child = new LinkedHashMap<>();
        child.put(7, child);
        child.put(null, "nil");
        assertTrue(store.putIfVersion(NS, "k", Map.of("child", child), 0));
        assertFalse(store.putIfVersion(NS, "k", invalid, 0));
        assertThrows(IllegalArgumentException.class, () -> store.putIfVersion(NS, "k", invalid, 1));
        StoreItem item = store.get(NS, "k");
        assertEquals(1L, item.version());
        Map<?, ?> copy = (Map<?, ?>) item.value().get("child");
        assertNotSame(child, copy);
        assertSame(copy, copy.get(7));
        assertEquals("nil", copy.get(null));
    }

    @Test
    void nestedKeysKeepIdentityAndCollisionsAbortWrites() {
        record Key(int id) {
            @Override
            public String toString() {
                throw new AssertionError("unexpected key conversion");
            }
        }
        InMemoryStore store = new InMemoryStore();
        Key first = new Key(7);
        Key second = new Key(7);
        Map<Key, Object> keys = new IdentityHashMap<>();
        keys.put(first, 1);
        keys.put(second, 2);
        store.put(NS, "k", Map.of("child", keys));

        Map<String, Object> wrapped = Map.of("child", Collections.unmodifiableMap(keys));
        assertThrows(IllegalArgumentException.class, () -> store.put(NS, "k", wrapped));
        assertThrows(IllegalArgumentException.class, () -> store.putIfVersion(NS, "k", wrapped, 1));
        StoreItem item = store.get(NS, "k");
        assertEquals(1L, item.version());
        Map<?, ?> copy = (Map<?, ?>) item.value().get("child");
        assertEquals(2, copy.size());
        assertEquals(1, copy.get(first));
        assertEquals(2, copy.get(second));
    }

    @Test
    void copyFailureLeavesOriginalValueAndVersionUnchanged() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("count", 1));
        Map<Object, Object> invalid = new LinkedHashMap<>();
        invalid.put(new ArrayList<>(List.of("mutable key")), "value");
        assertFalse(store.putIfVersion(NS, "k", Map.of("nested", invalid), 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.putIfVersion(NS, "k", Map.of("nested", invalid), 1));
        invalid.clear();
        invalid.put(new LinkedHashMap<>(), "value");
        assertThrows(
                IllegalArgumentException.class,
                () -> store.put(NS, "k", Map.of("nested", invalid)));
        assertEquals(1, store.get(NS, "k").value().get("count"));
        assertEquals(1L, store.get(NS, "k").version());
    }

    @Test
    @SuppressWarnings("unchecked")
    void duplicateBatchReadsAndNestedCasInputsRemainIndependent() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("list", List.of("original")));
        List<StoreItem> batch = store.getMany(NS, List.of("k", "k"));
        List<Object> first = (List<Object>) batch.get(0).value().get("list");
        first.add("update");
        assertEquals(List.of("original"), batch.get(1).value().get("list"));
        assertTrue(store.putIfVersion(NS, "k", batch.get(0).value(), 1));
        first.clear();
        assertEquals(List.of("original", "update"), store.get(NS, "k").value().get("list"));
    }

    @Test
    void nullsAndOpaqueLeavesKeepTheirExistingSemantics() {
        InMemoryStore store = new InMemoryStore();
        byte[] bytes = {1};
        Object leaf = new Object();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put(null, bytes);
        input.put("opaque", leaf);
        store.put(NS, "k", input);
        Map<String, Object> result = store.get(NS, "k").value();
        assertSame(bytes, result.get(null));
        assertSame(leaf, result.get("opaque"));
        assertTrue(store.putIfVersion(NS, "k", null, 1));
        assertNull(store.get(NS, "k").value());
    }

    @Test
    void putIfVersion_isAtomicUnderConcurrentWriters() throws Exception {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "counter", Map.of("n", 0));

        int writers = 16;
        int incrementsPerWriter = 50;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger retries = new AtomicInteger();

        for (int i = 0; i < writers; i++) {
            pool.submit(
                    () -> {
                        try {
                            start.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        for (int j = 0; j < incrementsPerWriter; j++) {
                            while (true) {
                                StoreItem cur = store.get(NS, "counter");
                                int n = (int) cur.value().get("n");
                                if (store.putIfVersion(
                                        NS, "counter", Map.of("n", n + 1), cur.version())) {
                                    break;
                                }
                                retries.incrementAndGet();
                            }
                        }
                    });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        StoreItem finalItem = store.get(NS, "counter");
        // No lost updates — every successful CAS contributed exactly +1.
        assertEquals(writers * incrementsPerWriter, finalItem.value().get("n"));
        // Version increments once per successful CAS plus the initial put.
        assertEquals(writers * incrementsPerWriter + 1L, finalItem.version());
    }

    @Test
    void putIfVersionZero_onMissingKeyAfterDelete_succeeds() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "k", Map.of("v", 1));
        store.delete(NS, "k");
        assertNull(store.get(NS, "k"));

        assertTrue(store.putIfVersion(NS, "k", Map.of("v", 99), 0L));
        assertEquals(1L, store.get(NS, "k").version());
    }
}
