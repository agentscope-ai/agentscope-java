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
package io.agentscope.extensions.postgresql.store;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.postgresql.PostgresDistributedStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGConnection;
import org.postgresql.ds.PGSimpleDataSource;
import org.postgresql.jdbc.PreferQueryMode;

/** Requires a UTF-8 PostgreSQL 12+ test database and permission to create schemas. */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
class PostgresBaseStoreIntegrationTest {

    private static final List<String> NAMESPACE = List.of("ws");
    private static final String TABLE = "Store";
    private static final String INDEX = "Store_key_prefix_idx";

    private PGSimpleDataSource dataSource;
    private String schema;
    private String qualifiedTable;
    private String runtimeRole;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        schema = "store_test_" + UUID.randomUUID().toString().replace("-", "");
        qualifiedTable = schema + ".\"" + TABLE + "\"";
        execute("CREATE SCHEMA " + schema);
    }

    @AfterEach
    void tearDown() throws Exception {
        execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        if (runtimeRole != null) {
            execute("DROP ROLE " + runtimeRole);
        }
    }

    @Test
    void optedInInitializationDoesNotAddAnIndexToAnExistingTable() throws Exception {
        createLegacyTable();
        PostgresBaseStore legacy = storeBuilder(dataSource).build();
        legacy.put(NAMESPACE, "/notes/a", Map.of("content", "keep"));
        assertEquals(List.of("/notes/a"), legacy.listKeys(NAMESPACE, "/notes/", 10, 0));
        assertEquals(1, indexCount());

        storeBuilder(dataSource).initializeSchema(true).build();
        PostgresBaseStore reopened = storeBuilder(dataSource).initializeSchema(true).build();

        assertEquals(1, indexCount());
        assertEquals(List.of("/notes/a"), reopened.listKeys(NAMESPACE, "/notes/", 10, 0));
        assertEquals("keep", reopened.get(NAMESPACE, "/notes/a").value().get("content"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("removal")
    void legacyStoreCanInitializeWithDmlOnlyRuntimeRole(boolean distributed) throws Exception {
        createLegacyTable();
        execute("ALTER TABLE " + qualifiedTable + " RENAME TO agentscope_store");
        var legacy = PostgresBaseStore.builder(dataSource).schemaName(schema).build();
        legacy.put(NAMESPACE, "/notes/legacy", Map.of("content", "keep"));

        DataSource runtime = runtimeDataSource(schema + ".agentscope_store");
        var reopened =
                assertDoesNotThrow(
                        () ->
                                distributed
                                        ? PostgresDistributedStore.create(runtime).baseStore()
                                        : PostgresBaseStore.builder(runtime)
                                                .schemaName(schema)
                                                .initializeSchema(true)
                                                .build());
        reopened.put(NAMESPACE, "/notes/new", Map.of());
        assertEquals(
                List.of("/notes/legacy", "/notes/new"),
                reopened.listKeys(NAMESPACE, "/notes/", 10, 0));
        assertEquals("keep", reopened.get(NAMESPACE, "/notes/legacy").value().get("content"));
        assertEquals(1, indexCount("agentscope_store"));
    }

    @Test
    @SuppressWarnings("removal")
    void migratedStoreCanInitializeWithoutTableOwnership() throws Exception {
        createLegacyTable();
        execute("ALTER TABLE " + qualifiedTable + " RENAME TO agentscope_store");
        String table = schema + ".agentscope_store";
        execute(
                "CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx ON "
                        + table
                        + " (namespace_path, item_key COLLATE \"C\")");
        DataSource runtime = runtimeDataSource(table);

        var wrapped = PostgresDistributedStore.create(runtime).baseStore();
        wrapped.put(NAMESPACE, "/notes/a", Map.of());
        assertEquals(List.of("/notes/a"), wrapped.listKeys(NAMESPACE, "/notes/", 10, 0));

        // An equivalent migration does not have to use the automatically generated name.
        execute(
                "ALTER INDEX "
                        + schema
                        + ".agentscope_store_key_prefix_idx RENAME TO migrated_prefix");
        execute("CREATE TABLE " + schema + ".agentscope_store_key_prefix_idx (id int)");
        PostgresBaseStore qualified =
                PostgresBaseStore.builder(runtime)
                        .schemaName(schema)
                        .initializeSchema(true)
                        .build();
        assertEquals(List.of("/notes/a"), qualified.listKeys(NAMESPACE, "/notes/", 10, 0));
    }

    private DataSource runtimeDataSource(String table) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT rolcreaterole OR rolsuper FROM pg_roles"
                                        + " WHERE rolname = current_user")) {
            assumeTrue(rs.next() && rs.getBoolean(1), "fixture cannot create a runtime role");
        }
        String role = schema + "_runtime";
        execute("CREATE ROLE " + role);
        runtimeRole = role;
        execute("GRANT " + role + " TO CURRENT_USER");
        execute("GRANT USAGE ON SCHEMA " + schema + " TO " + role);
        execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + table + " TO " + role);

        DataSource runtime = mock(DataSource.class);
        when(runtime.getConnection())
                .thenAnswer(
                        call -> {
                            Connection c = dataSource.getConnection();
                            try (Statement st = c.createStatement()) {
                                st.execute("SET ROLE " + role);
                                st.execute("SET search_path TO " + schema);
                            } catch (SQLException e) {
                                c.close();
                                throw e;
                            }
                            return c;
                        });

        return runtime;
    }

    @Test
    void initializationDoesNotIndexATableCreatedByAnotherConnection() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            Connection opener = mock(Connection.class, delegatesTo(connection));
            doAnswer(
                            call -> {
                                // The table was absent at lookup; another session wins the CREATE.
                                createLegacyTable();
                                return connection.createStatement();
                            })
                    .doAnswer(call -> connection.createStatement())
                    .when(opener)
                    .createStatement();
            DataSource racingDataSource = mock(DataSource.class);
            when(racingDataSource.getConnection()).thenReturn(opener);

            assertDoesNotThrow(() -> storeBuilder(racingDataSource).initializeSchema(true).build());
        }
        assertEquals(1, indexCount());
    }

    @Test
    void implicitInitializationCreatesTableInTheFirstSchema() throws Exception {
        String laterSchema = schema + "_later";
        execute("CREATE SCHEMA " + laterSchema);
        try {
            execute("CREATE TABLE " + laterSchema + ".agentscope_store (sentinel int)");
            dataSource.setCurrentSchema(schema + "," + laterSchema);
            var store = PostgresBaseStore.builder(dataSource).initializeSchema(true).build();
            assertEquals(2, indexCount("agentscope_store"));
            store.put(NAMESPACE, "notes", Map.of("v", 1));
            assertEquals(List.of("notes"), store.listKeys(NAMESPACE, "no", 10, 0));
        } finally {
            execute("DROP SCHEMA " + laterSchema + " CASCADE");
        }
    }

    @Test
    void initializationCreatesAnIndexAfterTheOldStoreIsRenamed() throws Exception {
        createLegacyTable();
        execute("CREATE INDEX \"" + INDEX + "\" ON " + qualifiedTable + " (namespace_path)");
        execute("ALTER TABLE " + qualifiedTable + " RENAME TO old_store");
        storeBuilder(dataSource).initializeSchema(true).build();
        assertEquals(2, indexCount());
        assertEquals(2, indexCount("old_store"));
    }

    @Test
    void nameKeyBatchMatchesPointReads() throws Exception {
        createLegacyTable();
        execute("ALTER TABLE " + qualifiedTable + " ALTER COLUMN item_key TYPE name");
        dataSource.setStringType("unspecified");
        var store = storeBuilder(dataSource).build();
        String key = "a".repeat(63);
        String alias = key + "z";
        store.put(NAMESPACE, key, Map.of("v", 1));
        var exact = store.get(NAMESPACE, key);
        var truncated = store.get(NAMESPACE, alias);
        assertEquals(new StoreItem(alias, Map.of("v", 1), 1L), truncated);
        assertEquals(
                List.of(truncated, exact, truncated),
                store.getMany(NAMESPACE, List.of(alias, "miss", key, alias)));
    }

    @Test
    void failedIndexCreationRollsBackTheNewTable() throws Exception {
        try (var c = dataSource.getConnection()) {
            assertThrows(
                    IllegalStateException.class,
                    () -> storeBuilder(sourceWithFailingIndex(c)).initializeSchema(true).build());
        }

        assertEquals(0, indexCount());
        storeBuilder(dataSource).initializeSchema(true).build();
        assertEquals(2, indexCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initializationPreservesTheCallersTransaction(boolean indexFailure) throws Exception {
        String marker = schema + ".caller_marker";
        execute("CREATE TABLE " + marker + " (id int)");
        try (var c = dataSource.getConnection();
                var st = c.createStatement()) {
            c.setAutoCommit(false);
            st.executeUpdate("INSERT INTO " + marker + " VALUES (1)");
            var source = indexFailure ? sourceWithFailingIndex(c) : borrowedSource(c);
            var builder = storeBuilder(source).initializeSchema(true);
            if (indexFailure) {
                assertThrows(IllegalStateException.class, builder::build);
            } else {
                builder.build();
            }
            try (var rs = st.executeQuery("SELECT count(*) FROM " + marker)) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
            c.rollback();
            try (var rs = st.executeQuery("SELECT count(*) FROM " + marker)) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            assertEquals(0, indexCount());
        }
    }

    @Test
    void failedCatalogLookupDoesNotAbortTheCallersTransaction() throws Exception {
        createLegacyTable();
        var runtime = runtimeDataSource(qualifiedTable);
        execute("REVOKE USAGE ON SCHEMA " + schema + " FROM " + runtimeRole);
        try (var c = runtime.getConnection();
                var st = c.createStatement()) {
            c.setAutoCommit(false);
            var builder = storeBuilder(borrowedSource(c)).initializeSchema(true);
            var error = assertThrows(IllegalStateException.class, builder::build);
            assertEquals("42501", ((SQLException) error.getCause()).getSQLState());
            try (var rs = st.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
            }
        }
    }

    private static DataSource sourceWithFailingIndex(Connection c) throws SQLException {
        var source = borrowedSource(c);
        var borrowed = source.getConnection();
        doAnswer(
                        call -> {
                            var real = c.createStatement();
                            var intercepted = mock(Statement.class, delegatesTo(real));
                            doAnswer(
                                            failure ->
                                                    real.executeUpdate(
                                                            "CREATE INDEX ON missing_table (id)"))
                                    .when(intercepted)
                                    .executeUpdate(
                                            org.mockito.ArgumentMatchers.startsWith(
                                                    "CREATE INDEX ON "));
                            return intercepted;
                        })
                .when(borrowed)
                .createStatement();
        return source;
    }

    private static DataSource borrowedSource(Connection c) throws SQLException {
        var borrowed = mock(Connection.class, delegatesTo(c));
        doNothing().when(borrowed).close();
        var source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(borrowed);
        return source;
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void legacyCitextBatchMatchesPointReadsAndKeepsPrefixesLiteral(
            boolean initializeSchema, boolean unspecifiedStrings) throws Exception {
        try (var c = dataSource.getConnection();
                var st = c.createStatement();
                var rs = st.executeQuery("SELECT to_regtype('citext') IS NOT NULL")) {
            assumeTrue(rs.next() && rs.getBoolean(1), "fixture has no citext extension");
        }
        createLegacyTable();
        execute("ALTER TABLE " + qualifiedTable + " ALTER COLUMN item_key TYPE citext");
        dataSource.setStringType(unspecifiedStrings ? "unspecified" : null);
        var store = storeBuilder(dataSource).initializeSchema(initializeSchema).build();
        store.put(NAMESPACE, "A%0", Map.of("content", "old"));
        store.put(NAMESPACE, "A%0", Map.of("content", "latest"));
        store.put(NAMESPACE, "Ax0", Map.of());
        store.put(NAMESPACE, "Beta", Map.of("content", "other"));
        store.put(List.of("ws", "child"), "missing", Map.of());

        assertEquals(List.of("A%0"), store.listKeys(NAMESPACE, "A%", 10, 0));
        assertEquals(List.of(), store.listKeys(NAMESPACE, "a%", 10, 0));

        var exact = new StoreItem("A%0", Map.of("content", "latest"), 2L);
        var beta = new StoreItem("Beta", Map.of("content", "other"), 1L);
        var alias = new StoreItem("a%0", exact.value(), exact.version());
        assertEquals(exact, store.get(NAMESPACE, "A%0"));
        assertEquals(beta, store.get(NAMESPACE, "Beta"));
        assertNull(store.get(NAMESPACE, "missing"));
        assertEquals(unspecifiedStrings ? alias : null, store.get(NAMESPACE, "a%0"));
        assertEquals(
                unspecifiedStrings ? List.of(alias, beta, exact, alias) : List.of(beta, exact),
                store.getMany(NAMESPACE, List.of("a%0", "Beta", "missing", "A%0", "a%0")));
    }

    @Test
    void batchReadDetectsCitextWhenTableIsCreatedAfterConstruction() throws Exception {
        try (var c = dataSource.getConnection();
                var st = c.createStatement();
                var rs = st.executeQuery("SELECT to_regtype('citext') IS NOT NULL")) {
            assumeTrue(rs.next() && rs.getBoolean(1), "fixture has no citext extension");
        }
        dataSource.setStringType("unspecified");
        var store = storeBuilder(dataSource).build();
        assertThrows(IllegalStateException.class, () -> store.getMany(NAMESPACE, List.of("notes")));
        execute("CREATE TABLE " + qualifiedTable + " ()");
        assertThrows(IllegalStateException.class, () -> store.getMany(NAMESPACE, List.of("notes")));
        execute("DROP TABLE " + qualifiedTable);
        createLegacyTable();
        execute("ALTER TABLE " + qualifiedTable + " ALTER COLUMN item_key TYPE citext");
        store.put(NAMESPACE, "Notes", Map.of("v", 1));

        String searchPath = dataSource.getCurrentSchema();
        dataSource.setCurrentSchema(schema);
        try {
            // Resolve the type with the extension schema off the search path.
            var exact = new StoreItem("Notes", Map.of("v", 1), 1L);
            assertEquals(List.of(exact), store.getMany(NAMESPACE, List.of("Notes")));
        } finally {
            dataSource.setCurrentSchema(searchPath);
        }

        var alias = store.get(NAMESPACE, "notes");
        assertEquals(new StoreItem("notes", Map.of("v", 1), 1L), alias);
        assertEquals(List.of(alias), store.getMany(NAMESPACE, List.of("notes")));
    }

    @Test
    void genericJdbcPlanUsesBothIndexBounds() throws Exception {
        createLegacyTable();
        // Apply the production migration separately from the default, no-DDL builder.
        execute(
                "CREATE INDEX CONCURRENTLY \""
                        + INDEX
                        + "\" ON "
                        + qualifiedTable
                        + " (namespace_path, item_key COLLATE \"C\")");
        execute(
                "INSERT INTO "
                        + qualifiedTable
                        + " SELECT 'ws' || chr(31), '/other/' || n, repeat('x', 256), 1, 0"
                        + " FROM generate_series(1, 20000) n");
        PostgresBaseStore store = storeBuilder(dataSource).build();
        store.put(NAMESPACE, "/notes/a", Map.of());
        execute("ANALYZE " + qualifiedTable);

        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SET plan_cache_mode = force_generic_plan");
            connection.unwrap(PGConnection.class).setPrepareThreshold(1);
            // Borrow the same physical connection so its JDBC prepared statement can be inspected.
            Connection borrowed = mock(Connection.class);
            when(borrowed.prepareStatement(anyString()))
                    .thenAnswer(
                            call -> connection.prepareStatement(call.getArgument(0, String.class)));
            DataSource reuse = mock(DataSource.class);
            when(reuse.getConnection()).thenReturn(borrowed);
            PostgresBaseStore preparedStore = storeBuilder(reuse).build();

            assertEquals(List.of("/notes/a"), preparedStore.listKeys(NAMESPACE, "/notes/", 1, 0));
            assertEquals(List.of(), preparedStore.listKeys(NAMESPACE, "/absent/", 1, 0));
            JsonNode plan = explainGenericListKeysPlan(statement);
            assertTrue(plan.findValuesAsText("Index Name").contains(INDEX), plan::toPrettyString);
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
    }

    @Test
    void listKeysPreservesLiteralUnicodePrefixesAndColumnOrder() throws Exception {
        execute("DROP SCHEMA " + schema);
        PostgresBaseStore store = storeBuilder(dataSource).initializeSchema(true).build();
        assertEquals(2, indexCount());
        String max = "\uDBFF\uDFFF";
        String emoji = "\uD83D\uDE00";
        String literal = "/%_!\\";
        String beforeSurrogates = "\uD7FF";
        String beforeSupplementary = "\uFFFF";
        for (String key :
                List.of(
                        literal,
                        literal + "a",
                        literal + "A",
                        literal + "\u00E4",
                        literal + emoji,
                        "/xy!\\not-a-match",
                        "/%_!not-a-match",
                        "/UPPER",
                        "/upper",
                        emoji,
                        emoji + max + "tail",
                        "\uD83D\uDE01",
                        beforeSurrogates + "tail",
                        "\uE000",
                        beforeSupplementary + "tail",
                        "\uD800\uDC00",
                        "a" + max + "tail",
                        "b",
                        max,
                        max + max + "tail")) {
            store.put(NAMESPACE, key, Map.of());
        }
        store.put(List.of("ws", "child"), literal + "child", Map.of());
        store.put(List.of("sibling"), literal + "sibling", Map.of());
        // Key listing must not deserialize a value, even if it is not valid JSON.
        execute("UPDATE " + qualifiedTable + " SET value_json = 'not-json'");

        List<String> ordered = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT item_key FROM "
                                        + qualifiedTable
                                        + " WHERE namespace_path = 'ws' || chr(31) ORDER BY"
                                        + " item_key")) {
            while (rs.next()) {
                ordered.add(rs.getString(1));
            }
        }
        for (String prefix :
                List.of(
                        literal,
                        "/upper",
                        emoji,
                        beforeSurrogates,
                        beforeSupplementary,
                        "a" + max,
                        max)) {
            List<String> expected = ordered.stream().filter(key -> key.startsWith(prefix)).toList();
            assertEquals(expected, store.listKeys(NAMESPACE, prefix, 100, 0), prefix);
            assertEquals(expected.subList(0, 1), store.listKeys(NAMESPACE, prefix, 1, -1), prefix);
            assertEquals(
                    expected.subList(1, expected.size()),
                    store.listKeys(NAMESPACE, prefix, 100, 1),
                    prefix);
        }
        assertEquals(ordered, store.listKeys(NAMESPACE, null, 100, 0));
        assertEquals(ordered, store.listKeys(NAMESPACE, "", 100, 0));
        assertEquals(List.of(), store.listKeys(NAMESPACE, literal, 1, 100));
    }

    @Test
    void listKeysFallsBackWhenTheClientCannotEncodeTheUpperBound() throws Exception {
        var writer = storeBuilder(dataSource).initializeSchema(true).build();
        writer.put(NAMESPACE, "/ÿ/file", Map.of());

        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        ds.setAllowEncodingChanges(true);
        ds.setPreferQueryMode(PreferQueryMode.SIMPLE);
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SET client_encoding TO LATIN1");
            var reader = storeBuilder(borrowedSource(connection)).build();
            assertEquals(List.of("/ÿ/file"), reader.listKeys(NAMESPACE, "/ÿ", 10, 0));
        }
    }

    @Test
    void listKeysSortsAndPagesByNonBytewiseColumnCollation() throws Exception {
        String collation = nonBytewiseCollation();
        assumeTrue(collation != null, "fixture has no deterministic collation sorting a before Z");
        createLegacyTable();
        execute(
                "ALTER TABLE "
                        + qualifiedTable
                        + " ALTER COLUMN item_key TYPE VARCHAR(255) COLLATE "
                        + collation);
        PostgresBaseStore store = storeBuilder(dataSource).initializeSchema(true).build();
        store.put(NAMESPACE, "/notes/Z", Map.of());
        store.put(NAMESPACE, "/notes/a", Map.of());

        // Bytewise order puts Z first, but the output and pagination use the column's collation.
        assertEquals(List.of("/notes/a", "/notes/Z"), store.listKeys(NAMESPACE, "/notes/", 10, 0));
        assertEquals(List.of("/notes/Z"), store.listKeys(NAMESPACE, "/notes/", 1, 1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void getManyMatchesPointReadsUnderCaseInsensitiveCollation(boolean unspecifiedStrings)
            throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT EXISTS (SELECT FROM pg_catalog.pg_collation"
                                        + " WHERE collprovider = 'i')")) {
            assertTrue(rs.next());
            assumeTrue(rs.getBoolean(1), "fixture PostgreSQL has no ICU collations");
        }
        execute(
                "CREATE COLLATION "
                        + schema
                        + ".case_insensitive (provider = icu, locale = 'und-u-ks-level2',"
                        + " deterministic = false)");
        createLegacyTable();
        execute(
                "ALTER TABLE "
                        + qualifiedTable
                        + " ALTER COLUMN item_key TYPE VARCHAR(255) COLLATE "
                        + schema
                        + ".case_insensitive");
        dataSource.setStringType(unspecifiedStrings ? "unspecified" : "varchar");
        var store = storeBuilder(dataSource).build();
        store.put(NAMESPACE, "Alpha", Map.of("content", "old"));
        store.put(NAMESPACE, "Alpha", Map.of("content", "latest"));
        store.put(NAMESPACE, "Beta", Map.of("content", "other"));
        store.put(List.of("ws", "child"), "missing", Map.of("content", "child"));

        var alias = store.get(NAMESPACE, "aLpHa");
        var beta = store.get(NAMESPACE, "bETA");
        assertEquals("aLpHa", alias.key());
        assertEquals(Map.of("content", "latest"), alias.value());
        assertEquals(2L, alias.version());
        var keys = new ArrayList<>(List.of("aLpHa", "missing", "Alpha"));
        keys.addAll(Collections.nCopies(500, "bETA"));
        keys.add("aLpHa");
        var expected = new ArrayList<>(List.of(alias, store.get(NAMESPACE, "Alpha")));
        expected.addAll(Collections.nCopies(500, beta));
        expected.add(alias);
        assertEquals(expected, store.getMany(NAMESPACE, keys));
    }

    private String nonBytewiseCollation() throws SQLException {
        try (Connection c = dataSource.getConnection();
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

    private PostgresBaseStore.Builder storeBuilder(DataSource source) {
        return PostgresBaseStore.builder(source).schemaName(schema).tableName(TABLE);
    }

    private void createLegacyTable() throws Exception {
        execute(
                """
                CREATE TABLE %s (
                    namespace_path VARCHAR(2048) NOT NULL,
                    item_key VARCHAR(255) NOT NULL,
                    value_json TEXT NOT NULL,
                    version BIGINT NOT NULL,
                    updated_at BIGINT NOT NULL,
                    PRIMARY KEY (namespace_path, item_key)
                )
                """
                        .formatted(qualifiedTable));
    }

    private void execute(String sql) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private int indexCount() throws Exception {
        return indexCount(TABLE);
    }

    private int indexCount(String table) throws Exception {
        try (Connection c = dataSource.getConnection();
                var ps =
                        c.prepareStatement(
                                "SELECT count(*) FROM pg_indexes WHERE schemaname = ? AND tablename"
                                        + " = ?")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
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
}
