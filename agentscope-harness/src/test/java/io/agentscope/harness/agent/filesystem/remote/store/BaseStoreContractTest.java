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
package io.agentscope.harness.agent.filesystem.remote.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link BaseStore} semantics.
 *
 * <p>Runs against {@link InMemoryStore} (canonical reference). RedisStore is omitted here because
 * harness does not pull jedis/testcontainers; other backends should match these semantics.
 *
 * <p><b>Namespace scope (canonical):</b> a namespace is a container, not a prefix. Every
 * operation, including {@link InMemoryStore#search} and {@link InMemoryStore#listKeys}, addresses
 * exactly the given namespace; items under child namespaces such as {@code ["a","b"]} are not
 * returned. Keys are only unique inside one namespace, so a recursive listing would hand out bare
 * keys that {@code getMany} cannot resolve.
 */
class BaseStoreContractTest {

    @Test
    void putGetRoundTrip_versionStartsAtOne() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");

        store.put(ns, "MEMORY.md", Map.of("content", "hello"));
        StoreItem item = store.get(ns, "MEMORY.md");

        assertNotNull(item);
        assertEquals("MEMORY.md", item.key());
        assertEquals("hello", item.value().get("content"));
        assertEquals(1L, item.version());
    }

    @Test
    void put_incrementsVersion() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");

        store.put(ns, "k", Map.of("v", 1));
        assertEquals(1L, store.get(ns, "k").version());

        store.put(ns, "k", Map.of("v", 2));
        assertEquals(2L, store.get(ns, "k").version());
        assertEquals(2, store.get(ns, "k").value().get("v"));
    }

    @Test
    void putIfVersion_successAndConflict() {
        BaseStore store = newStore();
        List<String> ns = List.of("cas");

        store.put(ns, "k", Map.of("v", 1));
        long v1 = store.get(ns, "k").version();

        assertTrue(store.putIfVersion(ns, "k", Map.of("v", 2), v1));
        assertEquals(2, store.get(ns, "k").value().get("v"));
        assertEquals(v1 + 1, store.get(ns, "k").version());

        assertFalse(store.putIfVersion(ns, "k", Map.of("v", 3), v1));
        assertEquals(2, store.get(ns, "k").value().get("v"));
    }

    @Test
    void putIfVersionZero_createIfAbsent() {
        BaseStore store = newStore();
        List<String> ns = List.of("create");

        assertTrue(store.putIfVersion(ns, "k", Map.of("v", 1), 0L));
        assertEquals(1L, store.get(ns, "k").version());

        assertFalse(store.putIfVersion(ns, "k", Map.of("v", 2), 0L));
        assertEquals(1, store.get(ns, "k").value().get("v"));
    }

    @Test
    void delete_isIdempotent() {
        BaseStore store = newStore();
        List<String> ns = List.of("del");

        store.put(ns, "k", Map.of("v", 1));
        store.delete(ns, "k");
        assertNull(store.get(ns, "k"));

        store.delete(ns, "k"); // second delete must not throw
        assertNull(store.get(ns, "k"));
    }

    @Test
    void search_staysInsideTheNamespace() {
        BaseStore store = newStore();

        store.put(List.of("a"), "parent", Map.of("where", "a"));
        store.put(List.of("a", "b"), "child", Map.of("where", "a/b"));

        List<StoreItem> found = store.search(List.of("a"), 100, 0);
        Set<String> keys = found.stream().map(StoreItem::key).collect(Collectors.toSet());

        assertEquals(Set.of("parent"), keys);
    }

    @Test
    void listKeys_returnsMatchingKeysInOrder() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");

        store.put(ns, "/memory/b.md", Map.of("c", 1));
        store.put(ns, "/memory/a.md", Map.of("c", 2));
        store.put(ns, "/other/c.md", Map.of("c", 3));

        assertEquals(
                List.of("/memory/a.md", "/memory/b.md"), store.listKeys(ns, "/memory/", 100, 0));
    }

    @Test
    void listKeys_appliesLimitAndOffset() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");
        for (int i = 0; i < 5; i++) {
            store.put(ns, "f" + i, Map.of("c", i));
        }

        assertEquals(List.of("f0", "f1"), store.listKeys(ns, "f", 2, 0));
        assertEquals(List.of("f2", "f3"), store.listKeys(ns, "f", 2, 2));
        assertEquals(List.of("f3", "f4"), store.listKeys(ns, "f", 2, 3));
        assertEquals(List.of(), store.listKeys(ns, "f", 2, 10));
    }

    @Test
    void defaultListKeysKeepsReadingAfterAShortPage() {
        BaseStore store = mock(BaseStore.class, CALLS_REAL_METHODS);
        List<String> ns = List.of("ws");
        doReturn(
                        List.of(
                                new StoreItem("other", Map.of(), 1),
                                new StoreItem("notes/a", Map.of(), 1)))
                .when(store)
                .search(ns, 100, 0);
        doReturn(List.of(new StoreItem("notes/b", Map.of(), 1))).when(store).search(ns, 100, 2);
        doReturn(List.of()).when(store).search(ns, 100, 3);

        assertEquals(List.of("notes/b"), store.listKeys(ns, "notes/", 1, 1));
        assertEquals(List.of("notes/a", "notes/b"), store.listKeys(ns, "notes/", 10, 0));
    }

    @Test
    void listKeys_emptyPrefixListsOwnNamespaceOnly() {
        BaseStore store = newStore();
        store.put(List.of("a"), "parent", Map.of("c", 1));
        store.put(List.of("a", "b"), "child", Map.of("c", 2));

        assertEquals(List.of("parent"), store.listKeys(List.of("a"), "", 100, 0));
    }

    @Test
    void listKeys_staysInsideTheNamespace() {
        BaseStore store = newStore();
        store.put(List.of("a"), "memory/x.md", Map.of("c", 1));
        store.put(List.of("ab"), "memory/y.md", Map.of("c", 2));
        store.put(List.of("a", "child"), "memory/z.md", Map.of("c", 3));

        assertEquals(List.of("memory/x.md"), store.listKeys(List.of("a"), "memory/", 100, 0));
        assertEquals(List.of("memory/y.md"), store.listKeys(List.of("ab"), "", 100, 0));
        assertEquals(List.of(), store.listKeys(List.of("other"), "", 100, 0));
    }

    @Test
    void everyListedKeyIsReadableByGetMany() {
        BaseStore store = newStore();
        store.put(List.of("a"), "x", Map.of("where", "parent"));
        store.put(List.of("a", "child"), "x", Map.of("where", "child"));

        List<String> keys = store.listKeys(List.of("a"), "", 100, 0);
        List<StoreItem> items = store.getMany(List.of("a"), keys);

        assertEquals(List.of("x"), keys);
        assertEquals(1, items.size());
        assertEquals("parent", items.get(0).value().get("where"));
    }

    @Test
    void listKeys_treatsWildcardCharactersLiterally() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");
        store.put(ns, "a%b.md", Map.of("c", 1));
        store.put(ns, "a_b.md", Map.of("c", 2));
        store.put(ns, "axb.md", Map.of("c", 3));

        // SQL back ends must escape LIKE metacharacters; a prefix scan is a literal prefix scan.
        assertEquals(List.of("a%b.md"), store.listKeys(ns, "a%", 100, 0));
        assertEquals(List.of("a_b.md"), store.listKeys(ns, "a_", 100, 0));
    }

    @Test
    void getMany_preservesRequestedOrderAndSkipsMissing() {
        BaseStore store = newStore();
        List<String> ns = List.of("ws");
        store.put(ns, "b", Map.of("c", 1));
        store.put(ns, "a", Map.of("c", 2));

        List<StoreItem> items = store.getMany(ns, List.of("a", "missing", "b"));

        assertEquals(2, items.size());
        assertEquals("a", items.get(0).key());
        assertEquals("b", items.get(1).key());
        assertEquals(List.of(), store.getMany(ns, List.of()));
    }

    private static BaseStore newStore() {
        return new InMemoryStore();
    }

    @Test
    void searchHandlesLargeLimitWithoutOverflow() {
        BaseStore store = newStore();
        store.put(List.of("ws"), "a", Map.of());
        store.put(List.of("ws"), "b", Map.of());
        assertEquals(
                List.of("b"),
                store.search(List.of("ws"), Integer.MAX_VALUE, 1).stream()
                        .map(StoreItem::key)
                        .toList());
        assertTrue(store.search(List.of("ws"), Integer.MAX_VALUE, Integer.MAX_VALUE).isEmpty());
        assertEquals("b", store.search(List.of("ws"), 1, 1).get(0).key());
        assertEquals(2, store.search(List.of("ws"), Integer.MAX_VALUE, 0).size());
        assertTrue(store.search(List.of("ws"), 0, 1).isEmpty());
    }
}
