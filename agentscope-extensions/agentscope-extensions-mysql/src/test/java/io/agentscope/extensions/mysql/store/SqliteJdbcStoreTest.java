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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class SqliteJdbcStoreTest {

    @TempDir Path tempDir;

    @Test
    void flatJournalNeedsOnlyTheLeafInsert() throws Exception {
        openStore();
        var database = dataSource();
        DataSource counted = mock(DataSource.class);
        when(counted.getConnection()).thenAnswer(unused -> database.getConnection());
        var adapter = JdbcStore.builder(counted).dialect(new SqliteJdbcStoreDialect()).build();
        var journal = new StoreJournalStorage(adapter, List.of("flat"));
        verifyNoInteractions(counted);
        assertTrue(journal.compareAndSet("agents/" + "a".repeat(300), 0, new byte[] {1}));
        verify(counted).getConnection();
    }

    @Test
    void listKeysAppliesLiteralCaseSensitivePrefixBeforePaging() {
        var store = openStore();
        var namespace = List.of("ws");
        store.put(namespace, "/MEMORY/a.md", Map.of());
        store.put(namespace, "/memory/!%_[]*?.md", Map.of());
        store.put(namespace, "/memory/b.md", Map.of());

        assertEquals(List.of("/memory/!%_[]*?.md"), store.listKeys(namespace, "/memory/", 1, 0));
        assertEquals(List.of("/memory/b.md"), store.listKeys(namespace, "/memory/", 1, 1));
        assertEquals(
                List.of("/memory/!%_[]*?.md"), store.listKeys(namespace, "/memory/!%_[]*?", 10, 0));
        assertEquals(3, store.listKeys(namespace, null, 10, 0).size());
    }

    @Test
    void searchDoesNotPassRawNamespaceToLegacyLikeOverride() {
        var dataSource = dataSource();
        var dialect =
                new SqliteJdbcStoreDialect() {
                    @Override
                    public String getSearchSql() {
                        return "SELECT item_key, value_json, version FROM %s"
                                + " WHERE namespace_path LIKE ? ESCAPE '!'"
                                + " ORDER BY item_key LIMIT ? OFFSET ?";
                    }
                };
        var store = JdbcStore.builder(dataSource).dialect(dialect).initializeSchema(true).build();
        var namespace = List.of("shared%_");
        store.put(namespace, "wanted", Map.of());
        store.put(List.of("sharedother"), "other", Map.of());
        store.put(List.of("shared%_", "child"), "child", Map.of());

        assertEquals(
                List.of("wanted"),
                store.search(namespace, 1, 0).stream().map(StoreItem::key).toList());
        assertEquals(List.of(), store.search(namespace, 1, 1));

        var migratedDialect =
                new SqliteJdbcStoreDialect() {
                    @Override
                    public String getSearchExactSql() {
                        return "SELECT item_key, value_json, version FROM %s"
                                + " WHERE namespace_path = ? AND version > 1"
                                + " ORDER BY item_key LIMIT ? OFFSET ?";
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
    void legacySearchSqlRetainsLikePatternSemantics() {
        assertTrue(new SqliteJdbcStoreDialect().getSearchSql().contains("LIKE ? ESCAPE '!'"));
    }

    @Test
    void listKeysUsesCustomEscapeBeforePaging() {
        // Exercise the portable LIKE template used when product detection is unavailable.
        var dialect =
                new PostgresJdbcStoreDialect(false) {
                    @Override
                    public char getLikeEscapeChar() {
                        return '#';
                    }
                };
        var store = JdbcStore.builder(dataSource()).dialect(dialect).initializeSchema(true).build();
        var namespace = List.of("ws");
        store.put(namespace, "/%_literal/a", Map.of());
        store.put(namespace, "/%_literal/b", Map.of());
        store.put(namespace, "/#wrong", Map.of());
        store.put(namespace, "/xxliteral/a", Map.of());
        store.put(namespace, "/#%_literal/a", Map.of());

        assertEquals(List.of("/%_literal/a"), store.listKeys(namespace, "/%_literal/", 1, 0));
        assertEquals(List.of("/%_literal/b"), store.listKeys(namespace, "/%_literal/", 1, 1));
        assertEquals(List.of(), store.listKeys(namespace, "/%_literal/", 1, 2));
        assertEquals(List.of("/#%_literal/a"), store.listKeys(namespace, "/#%_literal/", 10, 0));
    }

    @Test
    void listKeysUsesOneEncodingDecisionAndBothKeyBounds() throws Exception {
        var store = openStore();
        var namespace = List.of("ws");
        store.put(namespace, "/other/a", Map.of());
        store.put(namespace, "/😀", Map.of());
        store.put(namespace, "/😀/a", Map.of());
        store.put(namespace, "/😁", Map.of());
        try (Connection c = dataSource().getConnection()) {
            var statements = new ArrayList<String>();
            var probes = new AtomicInteger();
            Connection borrowed = mock(Connection.class);
            when(borrowed.createStatement())
                    .thenAnswer(
                            call -> {
                                if (probes.incrementAndGet() > 1) {
                                    throw new SQLException("Unexpected second encoding probe");
                                }
                                return c.createStatement();
                            });
            when(borrowed.prepareStatement(anyString()))
                    .thenAnswer(
                            call -> {
                                String sql = call.getArgument(0);
                                statements.add(sql);
                                return c.prepareStatement(sql);
                            });
            DataSource source = mock(DataSource.class);
            when(source.getConnection()).thenReturn(borrowed);
            var reader = JdbcStore.builder(source).dialect(new SqliteJdbcStoreDialect()).build();

            assertEquals(List.of("/😀", "/😀/a"), reader.listKeys(namespace, "/😀", 3, 0));
            assertEquals(1, probes.get());
            assertEquals(1, statements.size());
            try (PreparedStatement ps =
                            c.prepareStatement("EXPLAIN QUERY PLAN " + statements.get(0));
                    ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                String detail = rs.getString(4);
                assertTrue(
                        detail.contains("namespace_path=?")
                                && detail.contains("item_key>?")
                                && detail.contains("item_key<?"),
                        detail);
            }
        }
    }

    @Test
    void listKeysUsesByteFallbackOnNonUtf8Database() throws Exception {
        Path db = tempDir.resolve("utf16.db");
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + db.toAbsolutePath());
        try (Connection c = ds.getConnection();
                Statement st = c.createStatement()) {
            st.execute("PRAGMA encoding = 'UTF-16le'");
            st.execute(
                    new SqliteJdbcStoreDialect().getCreateTableSql().formatted("agentscope_store"));
        }
        try (Connection c = ds.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA encoding")) {
            assertTrue(rs.next());
            assertEquals("UTF-16le", rs.getString(1));
        }
        var store = JdbcStore.builder(ds).initializeSchema(true).build();
        var namespace = List.of("ws");
        store.put(namespace, "/ÿ/a", Map.of());
        store.put(namespace, "/Ā/b", Map.of());

        assertEquals(List.of("/ÿ/a"), store.listKeys(namespace, "/ÿ", 10, 0));
    }

    @Test
    void getManyPreservesPointReadMatchingAndRequestOrderAcrossBatches() throws Exception {
        var dataSource = dataSource();
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE agentscope_store (namespace_path TEXT NOT NULL,"
                            + " item_key TEXT COLLATE NOCASE NOT NULL, value_json TEXT NOT NULL,"
                            + " version INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
                            + " PRIMARY KEY (namespace_path, item_key))");
        }
        var store = JdbcStore.builder(dataSource).initializeSchema(true).build();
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

    private JdbcStore openStore() {
        return JdbcStore.builder(dataSource()).initializeSchema(true).build();
    }

    private SQLiteDataSource dataSource() {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("store.db"));
        return dataSource;
    }
}
