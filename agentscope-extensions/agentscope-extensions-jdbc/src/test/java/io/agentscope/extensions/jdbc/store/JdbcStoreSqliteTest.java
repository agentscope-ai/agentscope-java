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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.dialect.vendor.SqliteDialect;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** SQLite-specific behaviour of {@link JdbcStore}, which cannot express a binary LIKE. */
@DisplayName("JdbcStore on SQLite")
class JdbcStoreSqliteTest {

    @TempDir Path tempDir;

    private JdbcStore store;
    private SQLiteDataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("store.db").toAbsolutePath());
        store =
                JdbcStore.builder(dataSource)
                        .dialect(AbstractJdbcDialect.from(dataSource).build())
                        .build();
    }

    @Test
    @DisplayName("listKeys compares the key prefix case-sensitively, like get does")
    void listKeysMatchesPrefixCaseSensitively() {
        List<String> ns = List.of("ws");
        store.put(ns, "/MEMORY/a.md", Map.of("c", 1));
        store.put(ns, "/memory/b.md", Map.of("c", 2));

        assertEquals(List.of("/memory/b.md"), store.listKeys(ns, "/memory/", 10, 0));
    }

    @Test
    void listKeysMatchesNulAndMetacharactersLiterallyBeforePaging() {
        var namespace = List.of("ws");
        String prefix = "a\u0000b%_!/";
        store.put(namespace, prefix + "1", Map.of());
        store.put(namespace, prefix + "2", Map.of());
        store.put(namespace, "a\u0000c/0", Map.of());
        store.put(namespace, "a/0", Map.of());
        store.put(List.of("ws", "child"), prefix + "0", Map.of());

        assertEquals(List.of(prefix + "1"), store.listKeys(namespace, prefix, 1, 0));
        assertEquals(List.of(prefix + "2"), store.listKeys(namespace, prefix, 1, 1));
        assertEquals(List.of(), store.listKeys(namespace, prefix, 1, 2));
        assertEquals(4, store.listKeys(namespace, "", 10, 0).size());
        assertEquals(4, store.listKeys(namespace, null, 10, 0).size());
    }

    @Test
    void listKeysUsesBothKeyBoundsInTheQueryPlan() throws Exception {
        List<String> ns = List.of("ws");
        store.put(ns, "/other/a", Map.of());
        store.put(ns, "/notes/a", Map.of());
        try (Connection c = dataSource.getConnection()) {
            var bound = new SqliteDialect().storeListKeys(c, "ws\u001f", "/absent/", 1, 0);
            assertTrue(bound.sql().contains("COLLATE BINARY >= ?"), bound.sql());
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN QUERY PLAN " + bound.sql())) {
                for (int i = 0; i < bound.params().size(); i++) {
                    ps.setObject(i + 1, bound.params().get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    StringBuilder plan = new StringBuilder();
                    while (rs.next()) {
                        plan.append(rs.getString(4)).append('\n');
                    }
                    String detail = plan.toString();
                    assertTrue(
                            detail.contains("namespace_path=?")
                                    && detail.contains("item_key>?")
                                    && detail.contains("item_key<?"),
                            detail);
                }
            }
        }
    }

    @Test
    void listKeysUsesByteFallbackOnNonUtf8Database() throws Exception {
        Path db = tempDir.resolve("utf16.db");
        var utf16 = new SQLiteDataSource();
        utf16.setUrl("jdbc:sqlite:" + db.toAbsolutePath());
        try (Connection c = utf16.getConnection();
                Statement st = c.createStatement()) {
            st.execute("PRAGMA encoding = 'UTF-16le'");
        }
        var utf16Store =
                JdbcStore.builder(utf16).dialect(AbstractJdbcDialect.from(utf16).build()).build();
        List<String> ns = List.of("ws");
        utf16Store.put(ns, "/notes/a", Map.of());
        utf16Store.put(ns, "/notes/b", Map.of());
        utf16Store.put(ns, "/other/c", Map.of());

        assertEquals(List.of("/notes/a", "/notes/b"), utf16Store.listKeys(ns, "/notes/", 10, 0));
        assertEquals(List.of("/notes/a"), utf16Store.listKeys(ns, "/notes/", 1, 0));
        assertEquals(3, utf16Store.listKeys(ns, "", 10, 0).size());
    }

    @Test
    void getManyPreservesPointReadMatchingAndRequestOrderAcrossBatches() throws Exception {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("DROP TABLE agentscope_store");
            statement.execute(
                    "CREATE TABLE agentscope_store (namespace_path TEXT NOT NULL,"
                            + " item_key TEXT COLLATE NOCASE NOT NULL, value_json TEXT NOT NULL,"
                            + " version INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
                            + " PRIMARY KEY (namespace_path, item_key))");
        }
        var namespace = List.of("ws");
        store.put(namespace, "Note", Map.of("v", 1));
        store.put(namespace, "Note", Map.of("v", 2));
        store.put(namespace, "Other", Map.of("v", 3));
        store.put(List.of("ws", "child"), "missing", Map.of());
        var keys = new ArrayList<>(List.of("other", "note", "missing", "NOTE", "note"));
        keys.addAll(java.util.Collections.nCopies(510, "note"));

        assertEquals("note", store.get(namespace, "note").key());
        assertEquals(
                keys.stream()
                        .map(key -> store.get(namespace, key))
                        .filter(java.util.Objects::nonNull)
                        .toList(),
                store.getMany(namespace, keys));
    }
}
