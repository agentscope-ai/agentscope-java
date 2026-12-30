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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.dialect.vendor.SqliteDialect;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    void directoryMoveRollsBackAllDestinationsOnCheckFailure() throws Exception {
        try (var c = dataSource.getConnection();
                var ddl = c.createStatement()) {
            ddl.execute("DROP TABLE agentscope_store");
            ddl.execute(
                    """
                    CREATE TABLE agentscope_store (
                        namespace_path TEXT NOT NULL,
                        item_key TEXT NOT NULL CHECK (length(item_key) <= 16),
                        value_json TEXT NOT NULL, version INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                        PRIMARY KEY (namespace_path, item_key))
                    """);
        }
        var ns = List.of("ws");
        var fs = new RemoteFilesystem(store, rc -> ns, rc -> true, true);
        for (String key : List.of("/src/a", "/src/b", "/src/longer.txt", "/archive/a")) {
            store.put(ns, key, Map.of("content", key));
        }
        var before = store.search(ns, 10, 0);
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> fs.move(RuntimeContext.empty(), "src", "archive"));
        assertTrue(failure.getCause().getMessage().contains("CHECK"), failure::getMessage);
        assertEquals(before, store.search(ns, 10, 0));
        assertTrue(fs.move(RuntimeContext.empty(), "src", "dst").isSuccess());
        assertEquals(
                List.of("/dst/a", "/dst/b", "/dst/longer.txt"), store.listKeys(ns, "/dst/", 10, 0));
        assertTrue(store.listKeys(ns, "/src/", 10, 0).isEmpty());
    }

    @Test
    void writesCommitIndependentLeasesWithAutoCommitDisabled() throws Exception {
        DataSource leases = mock(DataSource.class);
        when(leases.getConnection())
                .thenAnswer(
                        call -> {
                            var c = dataSource.getConnection();
                            c.setAutoCommit(false);
                            return c;
                        });
        var writer = JdbcStore.builder(leases).dialect(new SqliteDialect()).build();
        var ns = List.of("ws");
        writer.putMany(ns, Map.of("/src/a", Map.of("v", 1)));
        assertTrue(writer.putIfVersion(ns, "/src/b", Map.of("v", 2), 0));
        assertTrue(writer.putIfVersion(ns, "/src/b", Map.of("v", 3), 1));

        var fs = new RemoteFilesystem(writer, ns);
        assertTrue(fs.move(RuntimeContext.empty(), "src", "dst").isSuccess());
        // The observer uses a separate connection for every read.
        assertEquals(List.of("/dst/a", "/dst/b"), store.listKeys(ns, "", 10, 0));
        assertEquals(Map.of("v", 1), store.get(ns, "/dst/a").value());
        assertEquals(Map.of("v", 3), store.get(ns, "/dst/b").value());
        var before = store.search(ns, 10, 0);
        var invalid = new LinkedHashMap<String, Map<String, Object>>();
        invalid.put("/dst/a", Map.of("v", 4));
        invalid.put("", Map.of());
        assertThrows(IllegalArgumentException.class, () -> writer.putMany(ns, invalid));
        assertEquals(before, store.search(ns, 10, 0));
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
        store.put(ns, "/😀", Map.of());
        store.put(ns, "/😀/a", Map.of());
        store.put(ns, "/😁", Map.of());
        try (Connection c = dataSource.getConnection()) {
            var statements = new ArrayList<String>();
            Connection borrowed = mock(Connection.class);
            when(borrowed.createStatement()).thenAnswer(call -> c.createStatement());
            when(borrowed.prepareStatement(anyString()))
                    .thenAnswer(
                            call -> {
                                String sql = call.getArgument(0);
                                statements.add(sql);
                                return c.prepareStatement(sql);
                            });
            DataSource source = mock(DataSource.class);
            when(source.getConnection()).thenReturn(borrowed);
            var reader = JdbcStore.builder(source).dialect(new SqliteDialect()).build();

            assertEquals(List.of("/😀", "/😀/a"), reader.listKeys(ns, "/😀", 3, 0));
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
        var utf16 = new SQLiteDataSource();
        utf16.setUrl("jdbc:sqlite:" + db.toAbsolutePath());
        try (Connection c = utf16.getConnection();
                Statement st = c.createStatement()) {
            st.execute("PRAGMA encoding = 'UTF-16le'");
            st.execute(new SqliteDialect().storeCreateTableDdls().get(0));
        }
        try (Connection c = utf16.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA encoding")) {
            assertTrue(rs.next());
            assertEquals("UTF-16le", rs.getString(1));
        }
        var utf16Store =
                JdbcStore.builder(utf16).dialect(AbstractJdbcDialect.from(utf16).build()).build();
        List<String> ns = List.of("ws");
        utf16Store.put(ns, "/ÿ/a", Map.of());
        utf16Store.put(ns, "/Ā/b", Map.of());

        assertEquals(List.of("/ÿ/a"), utf16Store.listKeys(ns, "/ÿ", 10, 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BINARY", "NOCASE", "RTRIM"})
    void moveUsesDatabaseKeyEquality(String collation) throws Exception {
        if (!collation.equals("BINARY")) {
            useKeyCollation(collation);
        }
        var ns = List.of("ws");
        var fs = new RemoteFilesystem(store, ns);
        String source = collation.equals("RTRIM") ? "/notes/draft.md " : "/notes/Draft.md";
        String target = "/notes/draft.md";
        var rc = RuntimeContext.empty();
        assertTrue(fs.write(rc, source, "ordinary text").isSuccess());
        var before = store.search(ns, 10, 0);

        var move = fs.move(rc, source, target);
        if (collation.equals("BINARY")) {
            assertTrue(move.isSuccess(), move::error);
            assertEquals(List.of(target), store.listKeys(ns, "", 10, 0));
            assertEquals("ordinary text", fs.read(rc, target, 0, 0).fileData().content());
        } else {
            assertFalse(move.isSuccess());
            assertEquals(before, store.search(ns, 10, 0));
            assertTrue(fs.move(rc, source, "/notes/archived.md").isSuccess());
            assertEquals(List.of("/notes/archived.md"), store.listKeys(ns, "", 10, 0));
            assertEquals(
                    "ordinary text", fs.read(rc, "/notes/archived.md", 0, 0).fileData().content());
        }
    }

    @Test
    void caseOnlyDirectoryMoveRespectsSqliteNocaseAndSourceAliasPrecedence() throws Exception {
        useKeyCollation("NOCASE");
        var ns = List.of("ws");
        var fs = new RemoteFilesystem(store, ns);
        store.put(ns, "/ÄDIR/a", Map.of("content", "canonical"));
        store.put(ns, "ÄDIR/a", Map.of("content", "legacy"));
        var before = store.search(ns, 10, 0);

        assertFalse(fs.move(RuntimeContext.empty(), "ÄDIR", "Ädir").isSuccess());
        assertEquals(before, store.search(ns, 10, 0));
        // SQLite NOCASE folds ASCII only.
        assertTrue(fs.move(RuntimeContext.empty(), "ÄDIR", "äDIR").isSuccess());
        assertEquals(List.of("/äDIR/a"), store.listKeys(ns, "", 10, 0));
        assertEquals(Map.of("content", "canonical"), store.get(ns, "/äDIR/a").value());
    }

    @Test
    void directoryMoveRejectsAnInexactDestinationInALaterBatch() throws Exception {
        useKeyCollation("NOCASE");
        var ns = List.of("ws");
        var fs = new RemoteFilesystem(store, ns);
        var rows = new LinkedHashMap<String, Map<String, Object>>();
        for (int i = 0; i < 500; i++) {
            rows.put("/src/f" + i, Map.of("content", "f" + i));
        }
        rows.put("/src/z", Map.of("content", "canonical"));
        rows.put("src/z", Map.of("content", "shadowed source"));
        rows.put("dst/f0", Map.of("content", "legacy destination"));
        rows.put("/dst/Z", Map.of("content", "other spelling"));
        store.putMany(ns, rows);
        var before = store.search(ns, 1000, 0);

        assertFalse(fs.move(RuntimeContext.empty(), "src", "dst").isSuccess());
        assertEquals(before, store.search(ns, 1000, 0));

        store.delete(ns, "/dst/Z");
        assertTrue(fs.move(RuntimeContext.empty(), "src", "dst").isSuccess());
        assertEquals(501, store.listKeys(ns, "", 1000, 0).size());
        assertEquals(Map.of("content", "canonical"), store.get(ns, "/dst/z").value());
        assertEquals(Map.of("content", "f0"), store.get(ns, "dst/f0").value());
    }

    private void useKeyCollation(String collation) throws Exception {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("DROP TABLE agentscope_store");
            statement.execute(
                    "CREATE TABLE agentscope_store (namespace_path TEXT NOT NULL,"
                            + " item_key TEXT COLLATE "
                            + collation
                            + " NOT NULL, value_json TEXT NOT NULL,"
                            + " version INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
                            + " PRIMARY KEY (namespace_path, item_key))");
        }
    }

    @Test
    void getManyPreservesPointReadMatchingAndRequestOrderAcrossBatches() throws Exception {
        useKeyCollation("NOCASE");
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
