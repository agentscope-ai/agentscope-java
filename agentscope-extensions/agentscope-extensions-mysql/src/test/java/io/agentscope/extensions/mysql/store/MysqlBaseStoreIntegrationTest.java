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
package io.agentscope.extensions.mysql.store;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real MySQL fixture; each test owns and removes a separate table. */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_MYSQL_URL", matches = ".+")
class MysqlBaseStoreIntegrationTest {

    private static final List<String> NAMESPACE = List.of("ws");
    private MysqlDataSource dataSource;
    private String table;
    private JdbcStore store;

    @BeforeEach
    void setUp() {
        dataSource = new MysqlDataSource();
        dataSource.setURL(System.getenv("AGENTSCOPE_TEST_MYSQL_URL"));
        dataSource.setUser(System.getenv("AGENTSCOPE_TEST_MYSQL_USER"));
        dataSource.setPassword(System.getenv("AGENTSCOPE_TEST_MYSQL_PASSWORD"));
        table = "store_test_" + UUID.randomUUID().toString().replace("-", "");
        store = reopen(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        execute("DROP TABLE IF EXISTS " + table);
    }

    @Test
    void listKeysTreatsWildcardCharactersLiterallyWithoutDecodingValues() throws Exception {
        String prefix = "/%_!\\";
        List<String> matching = List.of(prefix + "A", prefix + "a", prefix + "\u00e4");
        for (String key : matching) {
            store.put(NAMESPACE, key, Map.of());
        }
        store.put(NAMESPACE, "/xy!\\wrong", Map.of());
        store.put(NAMESPACE, "/%_!wrong", Map.of());
        store.put(List.of("ws", "child"), prefix + "child", Map.of());
        store.put(List.of("sibling"), prefix + "sibling", Map.of());
        execute("UPDATE " + table + " SET value_json = 'not-json'");

        assertEquals(matching, store.listKeys(NAMESPACE, prefix, 100, 0));
        assertEquals(List.of(matching.get(1)), store.listKeys(NAMESPACE, prefix, 1, 1));
        assertEquals(List.of(matching.get(0)), store.listKeys(NAMESPACE, prefix, 1, -1));
    }

    @Test
    void namespaceAndKeyCaseRemainDistinct() {
        store.put(NAMESPACE, "/notes/A", Map.of("owner", "upper"));
        store.put(NAMESPACE, "/notes/a", Map.of("owner", "lower"));
        store.put(List.of("WS"), "/notes/a", Map.of("owner", "other"));
        store.put(List.of("ws", "child"), "/notes/a", Map.of("owner", "child"));

        assertEquals(List.of("/notes/A", "/notes/a"), store.listKeys(NAMESPACE, "/notes/", 10, 0));
        assertEquals(List.of("/notes/A"), store.listKeys(NAMESPACE, "/notes/A", 10, 0));
        assertEquals("lower", store.get(NAMESPACE, "/notes/a").value().get("owner"));
        assertEquals("other", store.get(List.of("WS"), "/notes/a").value().get("owner"));
        assertEquals(
                List.of("/notes/a"),
                store.getMany(NAMESPACE, List.of("/notes/a", "/absent")).stream()
                        .map(StoreItem::key)
                        .toList());
    }

    @Test
    void maximumIntegerPagingAndEmptyPrefixesHaveBoundedResults() {
        store.put(NAMESPACE, "/notes/a", Map.of());
        store.put(NAMESPACE, "notes/b", Map.of());
        List<String> expected = List.of("/notes/a", "notes/b");

        assertEquals(expected, store.listKeys(NAMESPACE, null, Integer.MAX_VALUE, 0));
        assertEquals(expected, store.listKeys(NAMESPACE, "", Integer.MAX_VALUE, -1));
        assertEquals(
                List.of(), store.listKeys(NAMESPACE, "", Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals(List.of(), store.listKeys(NAMESPACE, "", 0, 0));
        assertEquals(List.of(), store.listKeys(NAMESPACE, "", -1, 0));
    }

    @Test
    void getManyPreservesRequestOrderDuplicatesAndVersionsAcrossBatches() {
        for (String key : List.of("a", "b", "c")) {
            store.put(NAMESPACE, key, Map.of("key", key));
        }
        store.put(NAMESPACE, "b", Map.of("key", "b", "updated", true));
        store.put(List.of("ws", "child"), "missing", Map.of("leak", true));
        List<String> requested = new ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            requested.add(i % 4 == 0 ? "missing" : i % 4 == 1 ? "c" : i % 4 == 2 ? "a" : "b");
        }
        List<StoreItem> found = reopen(false).getMany(NAMESPACE, requested);
        assertEquals(
                requested.stream().filter(key -> !key.equals("missing")).toList(),
                found.stream().map(StoreItem::key).toList());
        for (StoreItem item : found) {
            assertEquals(item.key(), item.value().get("key"));
            assertEquals(item.key().equals("b") ? 2L : 1L, item.version());
        }
        assertEquals(List.of(), store.getMany(NAMESPACE, List.of()));
        assertEquals(List.of(), store.getMany(NAMESPACE, null));
    }

    @Test
    void getManyUsesTheSameKeyMatchingAsPointReads() {
        store.put(NAMESPACE, "note", Map.of("v", 1));
        store.put(NAMESPACE, "note ", Map.of("v", 2));
        store.put(NAMESPACE, "文本", Map.of("v", 3));
        var requested = List.of("note ", "missing", "note", "文本", "note ");
        var expected =
                requested.stream()
                        .map(key -> store.get(NAMESPACE, key))
                        .filter(item -> item != null)
                        .toList();
        assertEquals(4, expected.size());
        assertEquals(expected, store.getMany(NAMESPACE, requested));
    }

    @Test
    void getManyKeepsRequestKeysWhenResultCharsetIsDifferent() throws Exception {
        store.put(NAMESPACE, "文本", Map.of("v", 3));
        var expected = store.get(NAMESPACE, "文本");
        dataSource.setCharacterEncoding("UTF-8");
        dataSource.setCharacterSetResults("latin1");
        for (boolean serverPrepared : List.of(false, true)) {
            dataSource.setUseServerPrepStmts(serverPrepared);
            var transcodingStore = reopen(false);
            assertEquals(List.of("文本"), transcodingStore.listKeys(NAMESPACE, "文", 10, 0));
            assertEquals(expected, transcodingStore.get(NAMESPACE, "文本"));
            assertEquals(
                    List.of(expected, expected),
                    transcodingStore.getMany(NAMESPACE, List.of("文本", "missing", "文本")));
        }
    }

    @Test
    void listKeysUsesLiteralPrefixOnCaseInsensitiveColumn() throws Exception {
        execute(
                "ALTER TABLE "
                        + table
                        + " MODIFY item_key VARCHAR(255) COLLATE utf8mb4_unicode_ci NOT NULL");
        store.put(NAMESPACE, "A0", Map.of());
        store.put(NAMESPACE, "a1", Map.of());
        store.put(NAMESPACE, "a2", Map.of());
        assertEquals(List.of("a2"), store.listKeys(NAMESPACE, "a", 1, 1));
    }

    @ParameterizedTest(name = "server prepared: {0}")
    @ValueSource(booleans = {false, true})
    void getManyReadsListedKeysOnALossyConnection(boolean serverPrepared) throws Exception {
        var unicodeNamespace = List.of("文本");
        StoreItem unicode = new StoreItem("文本", Map.of("body", "中文"), 2L);
        StoreItem collision = new StoreItem("??", Map.of("body", "替代"), 1L);
        store.put(NAMESPACE, unicode.key(), Map.of());
        store.put(NAMESPACE, unicode.key(), unicode.value());
        store.put(NAMESPACE, collision.key(), collision.value());
        store.put(unicodeNamespace, unicode.key(), unicode.value());
        store.put(List.of("??"), unicode.key(), Map.of("body", "foreign"));

        dataSource.setCharacterEncoding("ISO-8859-1");
        dataSource.setCharacterSetResults("latin1");
        dataSource.setUseServerPrepStmts(serverPrepared);
        dataSource.setEmulateUnsupportedPstmts(false);
        var reader = reopen(false);
        var listed = reader.listKeys(NAMESPACE, "文", 10, 0);
        var scoped = reader.listKeys(unicodeNamespace, "", 10, 0);
        assertEquals(List.of(unicode.key()), listed);
        assertEquals(listed, scoped);
        var requested = List.of("??", "missing", listed.get(0), "??", listed.get(0));
        assertAll(
                () ->
                        assertEquals(
                                List.of(collision, unicode, collision, unicode),
                                reader.getMany(NAMESPACE, requested)),
                () -> assertEquals(List.of(collision), reader.getMany(NAMESPACE, List.of("??"))),
                () ->
                        assertEquals(
                                List.of(new StoreItem(unicode.key(), unicode.value(), 1L)),
                                reader.getMany(unicodeNamespace, scoped)));
    }

    @Test
    void listsOriginalKeysFromALegacyLatin1Column() throws Exception {
        execute(
                "ALTER TABLE "
                        + table
                        + " MODIFY item_key VARCHAR(255) CHARACTER SET latin1 COLLATE"
                        + " latin1_swedish_ci NOT NULL");
        store.put(NAMESPACE, "Étage", Map.of());
        store.put(NAMESPACE, "eclair", Map.of());
        assertEquals(List.of("Étage"), store.listKeys(NAMESPACE, "É", 5, 0));
        var keys = List.of("Étage", "éTAGE", "absent", "éTAGE");
        for (boolean serverPrepared : List.of(false, true)) {
            dataSource.setUseServerPrepStmts(serverPrepared);
            var reopened = reopen(false);
            assertEquals(
                    keys.stream()
                            .map(k -> reopened.get(NAMESPACE, k))
                            .filter(java.util.Objects::nonNull)
                            .toList(),
                    reopened.getMany(NAMESPACE, keys));
        }
    }

    @Test
    void reopenedStoresRespectCreateAndUpdateCompareAndSet() {
        JdbcStore second = reopen(false);
        assertTrue(store.putIfVersion(NAMESPACE, "/notes/a", Map.of("v", 1), 0));
        assertFalse(second.putIfVersion(NAMESPACE, "/notes/a", Map.of("v", 2), 0));
        assertTrue(second.putIfVersion(NAMESPACE, "/notes/a", Map.of("v", 2), 1));
        assertFalse(store.putIfVersion(NAMESPACE, "/notes/a", Map.of("v", 3), 1));
        assertEquals(2, store.get(NAMESPACE, "/notes/a").value().get("v"));
        assertEquals(2L, store.get(NAMESPACE, "/notes/a").version());
        second.delete(NAMESPACE, "/notes/a");
        assertNull(store.get(NAMESPACE, "/notes/a"));
    }

    private JdbcStore reopen(boolean initialize) {
        return JdbcStore.builder(dataSource)
                .dialect(new MysqlJdbcStoreDialect())
                .tableName(table)
                .initializeSchema(initialize)
                .build();
    }

    private void execute(String sql) throws Exception {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
