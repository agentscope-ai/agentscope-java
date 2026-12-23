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
package io.agentscope.extensions.jdbc.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.store.JdbcStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.PGConnection;
import org.postgresql.ds.PGSimpleDataSource;
import org.postgresql.jdbc.PreferQueryMode;

/** Requires a PostgreSQL test database with permission to create schemas. */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
class PostgresJdbcStoreIntegrationTest {

    private static final List<String> NAMESPACE = List.of("ws");
    private static final String TABLE = "workspace_store";

    @Test
    void journalPreservesWideLegacyRowBesideAnOverflowRow() throws SQLException {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema);
        try {
            var store = open(ds, true);
            var flat = List.of("ws", "__agentscope_session_log_v1__");
            String legacy = "agents/" + "a".repeat(300) + "/head.json";
            String overflow = "agents/" + "z".repeat(2048) + "/head.json";
            store.put(flat, legacy, Map.of("bytes", "AQ=="));
            assertTrue(
                    new StoreJournalStorage(store, NAMESPACE)
                            .compareAndSet(overflow, 0, new byte[] {2}));
            var rebuilt = new StoreJournalStorage(open(ds, false), NAMESPACE);
            assertEquals(List.of(legacy, overflow), rebuilt.listPaths("agents/"));
            assertEquals(2, rebuilt.readAll(List.of(legacy, overflow)).size());
            assertTrue(rebuilt.compareAndSet(legacy, 1, new byte[] {3}));
            assertEquals(2, store.get(flat, legacy).version());
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void fixedWidthKeyBatchMatchesPointReads() throws SQLException {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema);
        try {
            open(ds, true);
            execute(ds, "ALTER TABLE " + TABLE + " ALTER COLUMN item_key TYPE char(4)");
            ds.setStringType("unspecified");
            var store = open(ds, false);
            store.put(NAMESPACE, "a", Map.of("v", 1));
            var exact = store.get(NAMESPACE, "a");
            var padded = store.get(NAMESPACE, "a ");
            assertEquals(new StoreItem("a ", Map.of("v", 1), 1L), padded);
            assertEquals(
                    List.of(padded, exact, padded),
                    store.getMany(NAMESPACE, List.of("a ", "miss", "a", "a ")));
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "false, varchar, EXTENDED",
        "false, unspecified, EXTENDED",
        "false, varchar, SIMPLE",
        "false, unspecified, SIMPLE",
        "true, varchar, EXTENDED",
        "true, unspecified, EXTENDED",
        "true, varchar, SIMPLE",
        "true, unspecified, SIMPLE"
    })
    void batchMatchesPointReadsAndKeepsPrefixesLiteral(
            boolean citext, String stringType, PreferQueryMode queryMode) throws SQLException {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        if (citext) {
            try (var c = ds.getConnection();
                    var st = c.createStatement();
                    var rs = st.executeQuery("SELECT to_regtype('citext') IS NOT NULL")) {
                assumeTrue(rs.next() && rs.getBoolean(1), "fixture has no citext extension");
            }
        }

        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema + ",public");
        try {
            open(ds, true);
            if (citext) {
                execute(ds, "ALTER TABLE " + TABLE + " ALTER COLUMN item_key TYPE citext");
            }
            ds.setStringType(stringType);
            ds.setPreferQueryMode(queryMode);
            var store = open(ds, false);

            store.put(NAMESPACE, "A%0", Map.of("content", "old"));
            store.put(NAMESPACE, "A%0", Map.of("content", "latest"));
            store.put(NAMESPACE, "Ax0", Map.of());
            store.put(NAMESPACE, "Beta", Map.of("content", "other"));
            store.put(List.of("ws", "child"), "missing", Map.of());

            var exact = new StoreItem("A%0", Map.of("content", "latest"), 2L);
            var beta = new StoreItem("Beta", Map.of("content", "other"), 1L);
            var alias = new StoreItem("a%0", exact.value(), exact.version());
            boolean aliasesMatch =
                    citext
                            && (stringType.equals("unspecified")
                                    || queryMode == PreferQueryMode.SIMPLE);

            assertEquals(List.of("A%0"), store.listKeys(NAMESPACE, "A%", 10, 0));
            assertEquals(List.of(), store.listKeys(NAMESPACE, "a%", 10, 0));
            assertEquals(exact, store.get(NAMESPACE, "A%0"));
            assertEquals(beta, store.get(NAMESPACE, "Beta"));
            assertNull(store.get(NAMESPACE, "missing"));
            assertEquals(aliasesMatch ? alias : null, store.get(NAMESPACE, "a%0"));
            if (citext
                    && stringType.equals("unspecified")
                    && queryMode == PreferQueryMode.EXTENDED) {
                ds.setCurrentSchema(schema);
                try {
                    assertEquals(List.of(exact), store.getMany(NAMESPACE, List.of("A%0")));
                } finally {
                    ds.setCurrentSchema(schema + ",public");
                }
            }
            assertEquals(List.of(), store.getMany(NAMESPACE, null));
            assertEquals(List.of(), store.getMany(NAMESPACE, List.of()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> store.getMany(NAMESPACE, Arrays.asList("Beta", null)));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> store.getMany(NAMESPACE, List.of("Beta", "")));
            assertEquals(
                    aliasesMatch
                            ? List.of(alias, beta, exact, alias, beta)
                            : List.of(beta, exact, beta),
                    store.getMany(
                            NAMESPACE, List.of("a%0", "Beta", "missing", "A%0", "a%0", "Beta")));
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @ParameterizedTest
    @CsvSource({"/absent/, false", "/笔记, false", "/Note/笔记, true"})
    void genericJdbcPlanUsesBothIndexBounds(String prefix, boolean citext) throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        ds.setPreferQueryMode(PreferQueryMode.EXTENDED);
        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema + ",public");
        try {
            if (citext) {
                try (var c = ds.getConnection();
                        var st = c.createStatement();
                        var row = st.executeQuery("SELECT to_regtype('citext') IS NOT NULL")) {
                    assumeTrue(row.next() && row.getBoolean(1), "fixture has no citext extension");
                }
                execute(
                        ds,
                        """
                        CREATE TABLE %s (
                            namespace_path VARCHAR(2048) NOT NULL,
                            item_key citext NOT NULL,
                            value_json TEXT NOT NULL,
                            version BIGINT NOT NULL,
                            updated_at BIGINT NOT NULL,
                            PRIMARY KEY (namespace_path, item_key)
                        )
                        """
                                .formatted(TABLE));
                open(ds, true);
                try (var c = ds.getConnection();
                        var st = c.createStatement();
                        var row =
                                st.executeQuery(
                                        "SELECT count(*) FROM pg_catalog.pg_index"
                                                + " WHERE indrelid = '"
                                                + TABLE
                                                + "'::regclass"
                                                + " AND indexprs IS NOT NULL")) {
                    row.next();
                    assertEquals(0, row.getInt(1), "existing table must use explicit migration");
                }
                execute(
                        ds,
                        "CREATE INDEX ON "
                                + TABLE
                                + " (namespace_path, (item_key::text) COLLATE pg_catalog.\"C\")");
            } else {
                open(ds, true);
            }
            execute(
                    ds,
                    "INSERT INTO "
                            + TABLE
                            + " SELECT 'ws' || chr(31), '/other/' || n, repeat('x', 256), 1, 0"
                            + " FROM generate_series(1, 20000) n");
            var store = open(ds, false);
            List<String> expected = List.of();
            if (prefix.endsWith("记")) {
                String match = prefix + "/file";
                store.put(NAMESPACE, match, Map.of());
                store.put(NAMESPACE, prefix.substring(0, prefix.length() - 1) + "讱", Map.of());
                if (citext) {
                    store.put(NAMESPACE, "/note/笔记/other", Map.of());
                }
                expected = List.of(match);
            }
            execute(ds, "ANALYZE " + TABLE);

            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("SET plan_cache_mode = force_generic_plan");
                connection.unwrap(PGConnection.class).setPrepareThreshold(1);
                // Borrow the same physical connection so its JDBC prepared statement can be
                // inspected.
                Connection borrowed = mock(Connection.class);
                when(borrowed.createStatement()).thenAnswer(call -> connection.createStatement());
                when(borrowed.prepareStatement(anyString()))
                        .thenAnswer(
                                call ->
                                        connection.prepareStatement(
                                                call.getArgument(0, String.class)));
                DataSource reuse = mock(DataSource.class);
                when(reuse.getConnection()).thenReturn(borrowed);
                var dialect =
                        AbstractJdbcDialect.from(ds)
                                .storeTableName(TABLE)
                                .autoCreateTable(false)
                                .build();
                var preparedStore = JdbcStore.builder(reuse).dialect(dialect).build();

                assertEquals(expected, preparedStore.listKeys(NAMESPACE, prefix, 2, 0));
                JsonNode plan = explainGenericListKeysPlan(statement);
                assertTrue(
                        plan.findValuesAsText("Index Cond").stream()
                                .map(cond -> cond.replaceAll("[()]|::text", ""))
                                .anyMatch(
                                        cond ->
                                                cond.contains("namespace_path = $1")
                                                        && cond.contains("item_key >= $2")
                                                        && cond.contains("item_key < $3")),
                        plan::toPrettyString);
            }
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void listKeysFallsBackWhenTheClientCannotEncodeTheUpperBound() throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        ds.setAllowEncodingChanges(true);
        ds.setPreferQueryMode(PreferQueryMode.SIMPLE);
        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema);
        try {
            open(ds, true).put(NAMESPACE, "/ÿ/file", Map.of());
            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("SET client_encoding TO LATIN1");
                Connection borrowed = mock(Connection.class);
                when(borrowed.createStatement()).thenAnswer(call -> connection.createStatement());
                when(borrowed.prepareStatement(anyString()))
                        .thenAnswer(
                                call ->
                                        connection.prepareStatement(
                                                call.getArgument(0, String.class)));
                DataSource source = mock(DataSource.class);
                when(source.getConnection()).thenReturn(borrowed);
                var reader =
                        JdbcStore.builder(source)
                                .dialect(
                                        AbstractJdbcDialect.from(ds)
                                                .storeTableName(TABLE)
                                                .autoCreateTable(false)
                                                .build())
                                .build();

                assertEquals(List.of("/ÿ/file"), reader.listKeys(NAMESPACE, "/ÿ", 10, 0));
            }
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void listKeysPreservesColumnOrderAndFallsBackWithoutSafeUpperBound() throws SQLException {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        String schema = "jdbc_test_" + UUID.randomUUID().toString().replace("-", "");
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema + ",public");
        try {
            open(ds, true);
            String collation = nonBytewiseCollation(ds);
            assumeTrue(
                    collation != null, "fixture has no deterministic collation sorting a before Z");
            execute(
                    ds,
                    "ALTER TABLE "
                            + TABLE
                            + " ALTER COLUMN item_key TYPE VARCHAR(2048) COLLATE "
                            + collation);
            var store = open(ds, false);
            String literal = "/%_!\\";
            String max = "\uDBFF\uDFFF";
            String emoji = "\uD83D\uDE00";
            for (String key :
                    List.of(
                            literal,
                            literal + "a",
                            literal + "\u00E4",
                            literal + emoji,
                            "/notes/Z",
                            "/notes/a",
                            emoji,
                            emoji + max + "tail",
                            max)) {
                store.put(NAMESPACE, key, Map.of());
            }
            store.put(List.of("ws", "child"), literal + "child", Map.of());

            List<String> ordered = new ArrayList<>();
            try (Connection c = ds.getConnection();
                    Statement st = c.createStatement();
                    ResultSet rs =
                            st.executeQuery(
                                    "SELECT item_key FROM "
                                            + TABLE
                                            + " WHERE namespace_path = 'ws' || chr(31)"
                                            + " ORDER BY item_key")) {
                while (rs.next()) {
                    ordered.add(rs.getString(1));
                }
            }
            for (String prefix : List.of(literal, "/notes/", emoji, max, "/absent/")) {
                List<String> expected =
                        ordered.stream().filter(key -> key.startsWith(prefix)).toList();
                assertEquals(expected, store.listKeys(NAMESPACE, prefix, 100, 0), prefix);
                if (!expected.isEmpty()) {
                    assertEquals(
                            expected.subList(0, 1),
                            store.listKeys(NAMESPACE, prefix, 1, -1),
                            prefix);
                }
            }
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static String nonBytewiseCollation(PGSimpleDataSource ds) throws SQLException {
        try (Connection c = ds.getConnection();
                Statement st = c.createStatement();
                Statement compare = c.createStatement();
                ResultSet candidates =
                        st.executeQuery(
                                """
                                SELECT format('pg_catalog.%I', collname)
                                FROM pg_catalog.pg_collation
                                WHERE collnamespace = 'pg_catalog'::regnamespace
                                  AND collisdeterministic
                                  AND collencoding IN (-1, pg_char_to_encoding('UTF8'))
                                ORDER BY CASE collname WHEN 'default' THEN 0
                                                       WHEN 'und-x-icu' THEN 1 ELSE 2 END, collname
                                """)) {
            while (candidates.next()) {
                String collation = candidates.getString(1);
                try (ResultSet result =
                        compare.executeQuery("SELECT 'a' COLLATE " + collation + " < 'Z'")) {
                    if (result.next() && result.getBoolean(1)) {
                        return collation;
                    }
                }
            }
            return null;
        }
    }

    private static JsonNode explainGenericListKeysPlan(Statement statement) throws Exception {
        String explain;
        try (ResultSet rs =
                statement.executeQuery(
                        """
                        SELECT name, cardinality(parameter_types) FROM pg_prepared_statements
                        WHERE NOT from_sql
                        AND statement LIKE 'SELECT item_key FROM %'
                        """)) {
            assertTrue(rs.next(), "listKeys did not create a server-side JDBC prepared statement");
            String args = String.join(", ", Collections.nCopies(rs.getInt(2), "NULL"));
            explain = "EXPLAIN (FORMAT JSON) EXECUTE \"" + rs.getString(1) + "\"(" + args + ")";
        }
        try (ResultSet rs = statement.executeQuery(explain)) {
            assertTrue(rs.next());
            return new ObjectMapper().readTree(rs.getString(1));
        }
    }

    private static JdbcStore open(PGSimpleDataSource ds, boolean create) {
        var dialect =
                AbstractJdbcDialect.from(ds).storeTableName(TABLE).autoCreateTable(create).build();
        return JdbcStore.builder(ds).dialect(dialect).build();
    }

    private static void execute(PGSimpleDataSource ds, String sql) throws SQLException {
        try (var c = ds.getConnection();
                var st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
