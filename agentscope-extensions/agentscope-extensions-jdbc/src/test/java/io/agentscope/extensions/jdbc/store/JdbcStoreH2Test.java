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
package io.agentscope.extensions.jdbc.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.extensions.jdbc.H2TestSupport;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.dialect.BoundSql;
import io.agentscope.extensions.jdbc.dialect.vendor.H2Dialect;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * H2 in-memory integration tests for {@link JdbcStore}.
 *
 * @author shanhongyu
 */
@DisplayName("JdbcStore H2 integration tests")
class JdbcStoreH2Test {

    private JdbcStore store;
    private DataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = H2TestSupport.createDataSource("jdbc_store_test");
        // Tables are created and validated by the dialect builder in one pass.
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(dataSource).build();
        store = JdbcStore.builder(dataSource).dialect(dialect).build();
    }

    @Test
    @DisplayName("put and get round-trips a value")
    void putAndGetRoundTrip() {
        List<String> ns = List.of("agents", "my-agent");
        Map<String, Object> value = Map.of("key", "value", "count", 42);

        store.put(ns, "item1", value);
        StoreItem result = store.get(ns, "item1");

        assertNotNull(result);
        assertEquals("item1", result.key());
        assertEquals("value", result.value().get("key"));
        assertEquals(42, result.value().get("count"));
        assertEquals(1L, result.version());
    }

    @Test
    @DisplayName("get returns null for missing key")
    void getReturnsNullForMissingKey() {
        StoreItem result = store.get(List.of("ns"), "nonexistent");
        assertNull(result);
    }

    @Test
    @DisplayName("put updates version on overwrite")
    void putUpdatesVersion() {
        List<String> ns = List.of("ns");
        store.put(ns, "k", Map.of("v", 1));
        store.put(ns, "k", Map.of("v", 2));

        StoreItem result = store.get(ns, "k");
        assertEquals(2L, result.version());
        assertEquals(2, result.value().get("v"));
    }

    @Test
    @DisplayName("putIfVersion with expectedVersion=0 creates new item")
    void putIfVersionCreateNew() {
        boolean success = store.putIfVersion(List.of("ns"), "k", Map.of("v", 1), 0L);
        assertTrue(success);
        assertEquals(1L, store.get(List.of("ns"), "k").version());
    }

    @Test
    @DisplayName("putIfVersion with expectedVersion=0 fails on existing key")
    void putIfVersionCreateFailsOnExisting() {
        store.putIfVersion(List.of("ns"), "k", Map.of("v", 1), 0L);
        boolean success = store.putIfVersion(List.of("ns"), "k", Map.of("v", 2), 0L);
        assertFalse(success);
    }

    @Test
    @DisplayName("putIfVersion with matching version succeeds")
    void putIfVersionMatchingSucceeds() {
        store.put(List.of("ns"), "k", Map.of("v", 1));
        long version = store.get(List.of("ns"), "k").version();

        boolean success = store.putIfVersion(List.of("ns"), "k", Map.of("v", 2), version);
        assertTrue(success);
        assertEquals(2L, store.get(List.of("ns"), "k").version());
    }

    @Test
    @DisplayName("putIfVersion with stale version fails")
    void putIfVersionStaleFails() {
        store.put(List.of("ns"), "k", Map.of("v", 1));
        store.put(List.of("ns"), "k", Map.of("v", 2)); // version now 2

        boolean success = store.putIfVersion(List.of("ns"), "k", Map.of("v", 3), 1L);
        assertFalse(success);
    }

    @Test
    @DisplayName("delete removes item")
    void deleteRemovesItem() {
        store.put(List.of("ns"), "k", Map.of("v", 1));
        store.delete(List.of("ns"), "k");
        assertNull(store.get(List.of("ns"), "k"));
    }

    @Test
    @DisplayName("search returns items in the namespace with pagination")
    void searchReturnsItemsWithPagination() {
        List<String> ns = List.of("parent");
        store.put(ns, "b", Map.of("v", 2));
        store.put(ns, "a", Map.of("v", 1));
        store.put(ns, "c", Map.of("v", 3));
        store.put(List.of("parent", "child"), "d", Map.of("v", 4));

        List<StoreItem> results = store.search(List.of("parent"), 10, 0);
        assertEquals(3, results.size(), "a child namespace is a different container");
        assertEquals("a", results.get(0).key(), "should be ordered by key");
    }

    @Test
    void exactNamespaceSearchDoesNotPassRawNamesToTheLegacyLikeHook() {
        H2Dialect customDialect =
                new H2Dialect() {
                    @Override
                    public BoundSql storeSearch(String pattern, int limit, int offset) {
                        return new BoundSql(
                                "SELECT item_key, value_json, version FROM "
                                        + storeTableName()
                                        + " WHERE namespace_path LIKE ? ESCAPE '!'"
                                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                                pattern,
                                limit,
                                offset);
                    }
                };
        JdbcStore custom = JdbcStore.builder(dataSource).dialect(customDialect).build();
        List<String> namespace = List.of("shared%_");
        custom.put(namespace, "wanted", Map.of());
        custom.put(List.of("sharedother"), "other", Map.of());

        assertEquals(
                List.of("wanted"),
                custom.search(namespace, 10, 0).stream().map(StoreItem::key).toList());

        var migratedDialect =
                new H2Dialect() {
                    @Override
                    public BoundSql storeSearchExact(String namespacePath, int limit, int offset) {
                        return new BoundSql(
                                "SELECT item_key, value_json, version FROM "
                                        + storeTableName()
                                        + " WHERE namespace_path = ? AND version > 1"
                                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                                namespacePath,
                                limit,
                                offset);
                    }
                };
        var migrated = JdbcStore.builder(dataSource).dialect(migratedDialect).build();
        assertEquals(List.of(), migrated.search(namespace, 10, 0));
        migrated.put(namespace, "wanted", Map.of());
        migrated.put(List.of("sharedother"), "other", Map.of());
        assertEquals(
                List.of("wanted"),
                migrated.search(namespace, 10, 0).stream().map(StoreItem::key).toList());
    }

    @Test
    @DisplayName("getMany reads the namespace it was asked for, never a child namespace")
    void getManyStaysInsideTheNamespace() {
        store.put(List.of("a"), "x", Map.of("v", "parent"));
        store.put(List.of("a", "child"), "x", Map.of("v", "child"));
        store.put(List.of("a", "child"), "only-child", Map.of("v", "child"));

        List<String> keys = store.listKeys(List.of("a"), "", 10, 0);
        List<StoreItem> items = store.getMany(List.of("a"), keys);

        assertEquals(List.of("x"), keys);
        assertEquals(1, items.size());
        assertEquals("parent", items.get(0).value().get("v"));
    }

    @Test
    @DisplayName("search respects limit and offset")
    void searchRespectsLimitOffset() {
        List<String> ns = List.of("ns");
        for (int i = 0; i < 5; i++) {
            store.put(ns, "key" + i, Map.of("v", i));
        }

        List<StoreItem> page = store.search(ns, 2, 1);
        assertEquals(2, page.size());
        assertEquals("key1", page.get(0).key());
        assertEquals("key2", page.get(1).key());
    }

    @Test
    @DisplayName("listKeys pages by key prefix without reading values")
    void listKeysPagesByPrefix() {
        assertTrue(store.supportsNativeKeyListing());
        List<String> ns = List.of("shared");
        for (int i = 0; i < 5; i++) {
            store.put(ns, "/memory/m" + i + ".md", Map.of("content", "x"));
        }
        for (int i = 0; i < 5; i++) {
            store.put(ns, "/agents/a" + i + "/sessions/s1/log", Map.of("content", "x"));
        }
        // A sibling namespace must not leak into the listing.
        store.put(List.of("other"), "/memory/m0.md", Map.of("content", "x"));

        assertEquals(
                List.of("/memory/m0.md", "/memory/m1.md", "/memory/m2.md", "/memory/m3.md"),
                store.listKeys(ns, "/memory/", 4, 0));
        assertEquals(List.of("/memory/m4.md"), store.listKeys(ns, "/memory/", 4, 4));
        assertEquals(List.of(), store.listKeys(ns, "/nope/", 10, 0));
    }

    @Test
    @DisplayName("listKeys escapes LIKE metacharacters in the prefix")
    void listKeysEscapesWildcards() {
        List<String> ns = List.of("shared");
        store.put(ns, "/a%b.md", Map.of("content", "x"));
        store.put(ns, "/a_b.md", Map.of("content", "x"));
        store.put(ns, "/axb.md", Map.of("content", "x"));

        assertEquals(List.of("/a%b.md"), store.listKeys(ns, "/a%", 10, 0));
        assertEquals(List.of("/a_b.md"), store.listKeys(ns, "/a_", 10, 0));
    }

    @Test
    @DisplayName("getMany returns requested order and skips missing keys")
    void getManyReturnsRequestedOrder() {
        List<String> ns = List.of("shared");
        store.put(ns, "b", Map.of("v", 1));
        store.put(ns, "a", Map.of("v", 2));

        List<StoreItem> items = store.getMany(ns, List.of("a", "missing", "b"));

        assertEquals(2, items.size());
        assertEquals("a", items.get(0).key());
        assertEquals(2, items.get(0).value().get("v"));
        assertEquals("b", items.get(1).key());
    }

    @Test
    void getManyPreservesCaseInsensitivePointReadsAcrossBatches() throws Exception {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE agentscope_store ALTER COLUMN item_key VARCHAR_IGNORECASE(255)");
        }
        var namespace = List.of("ws");
        store.put(namespace, "Note", Map.of("v", 1));
        store.put(namespace, "Note", Map.of("v", 2));
        assertEquals(List.of(), store.listKeys(namespace, "no", 1, 0));
        assertEquals(List.of("Note"), store.listKeys(namespace, "No", 1, 0));
        store.put(List.of("ws", "child"), "missing", Map.of());
        var keys = new ArrayList<>(List.of("note", "missing", "NOTE", "note"));
        for (int i = 0; i < 510; i++) {
            store.put(namespace, "Key" + i, Map.of("v", i));
            keys.add("key" + i);
        }

        assertEquals(
                keys.stream()
                        .map(key -> store.get(namespace, key))
                        .filter(java.util.Objects::nonNull)
                        .toList(),
                store.getMany(namespace, keys));
    }

    @Test
    @DisplayName("getMany reads more keys than a single statement can bind")
    void getManyReadsBeyondOneStatement() {
        List<String> ns = List.of("shared");
        List<String> keys = new java.util.ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            String key = String.format("k%04d", i);
            keys.add(key);
            store.put(ns, key, Map.of("v", i));
        }

        List<StoreItem> items = store.getMany(ns, keys);

        assertEquals(keys.size(), items.size(), "every key must come back across chunks");
        assertEquals(keys, items.stream().map(StoreItem::key).toList(), "order must be preserved");
        assertEquals(0, items.get(0).value().get("v"));
        assertEquals(499, items.get(499).value().get("v"));
        assertEquals(500, items.get(500).value().get("v"), "first key of the second statement");
        assertEquals(1199, items.get(1199).value().get("v"));
    }
}
