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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.store.JdbcStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.postgresql.jdbc.PreferQueryMode;

/** Requires a PostgreSQL test database with permission to create schemas. */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
class PostgresJdbcStoreIntegrationTest {

    private static final List<String> NAMESPACE = List.of("ws");
    private static final String TABLE = "workspace_store";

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
            assertEquals(List.of(), store.getMany(NAMESPACE, null));
            assertEquals(List.of(), store.getMany(NAMESPACE, List.of()));
            assertEquals(
                    aliasesMatch
                            ? List.of(alias, beta, exact, alias, beta)
                            : List.of(beta, exact, beta),
                    store.getMany(
                            NAMESPACE,
                            Arrays.asList("a%0", "Beta", null, "missing", "A%0", "a%0", "Beta")));
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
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
