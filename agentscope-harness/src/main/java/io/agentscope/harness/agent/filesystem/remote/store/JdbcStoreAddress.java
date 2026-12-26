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

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import javax.sql.DataSource;

/** Cached address limits for a configured SQL store table. */
public final class JdbcStoreAddress {
    private static final String POSTGRES_LIMITS =
            """
            SELECT attname,
                   CASE
                     WHEN atttypid = 'pg_catalog.text'::pg_catalog.regtype THEN NULL
                     WHEN atttypid IN ('pg_catalog.varchar'::pg_catalog.regtype,
                                       'pg_catalog.bpchar'::pg_catalog.regtype)
                       THEN CASE WHEN atttypmod >= 4 THEN atttypmod - 4 END
                     ELSE 0
                   END
            FROM pg_catalog.pg_attribute
            WHERE attrelid = pg_catalog.to_regclass(?) AND NOT attisdropped
              AND attname IN ('namespace_path', 'item_key')
            """;
    private static final int UNBOUNDED = Integer.MAX_VALUE;

    private final DataSource dataSource;
    private final String table;
    private volatile Limits limits;

    /** The table name must already be validated by the adapter. */
    public JdbcStoreAddress(DataSource dataSource, String table) {
        this.dataSource = dataSource;
        this.table = table;
    }

    public void validate(String namespace, String key) {
        var observed = limits;
        if (observed == null) {
            synchronized (this) {
                observed = limits;
                if (observed == null) limits = observed = inspect();
            }
        }
        check("namespace_path", namespace, observed.namespace(), observed.utf16());
        check("item_key", key, observed.key(), observed.utf16());
    }

    private static void check(String column, String value, int limit, boolean utf16) {
        if (limit == 0) {
            throw new IllegalArgumentException(
                    "Unsupported PostgreSQL type for "
                            + column
                            + "; remote-only addresses require TEXT, VARCHAR, or CHAR");
        }
        if (value.length() <= limit) return;
        int length = utf16 ? value.length() : value.codePointCount(0, value.length());
        if (length > limit) {
            throw new IllegalArgumentException(
                    "Encoded " + column + " length " + length + " exceeds SQL limit " + limit);
        }
    }

    private Limits inspect() {
        try (var connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            return switch (product) {
                case "PostgreSQL" -> postgresLimits(connection);
                case "MySQL", "MariaDB", "H2" -> jdbcLimits(connection, "H2".equals(product));
                default -> new Limits(UNBOUNDED, UNBOUNDED, false);
            };
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot inspect SQL store address limits", e);
        }
    }

    private Limits postgresLimits(Connection connection) throws SQLException {
        // JDBC precision for TEXT or unconstrained VARCHAR can be just a driver default.
        int namespace = UNBOUNDED;
        int key = UNBOUNDED;
        try (var statement = connection.prepareStatement(POSTGRES_LIMITS)) {
            statement.setString(1, table);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    int width = rows.getInt(2);
                    if (rows.wasNull()) width = UNBOUNDED;
                    if (rows.getString(1).equals("namespace_path")) namespace = width;
                    else key = width;
                }
            }
        }
        return new Limits(namespace, key, false);
    }

    private Limits jdbcLimits(Connection connection, boolean utf16) throws SQLException {
        try (var statement = connection.createStatement();
                var rows =
                        statement.executeQuery(
                                "SELECT namespace_path, item_key FROM " + table + " WHERE 1=0")) {
            var metadata = rows.getMetaData();
            return new Limits(
                    characterLimit(metadata.getColumnTypeName(1), metadata.getPrecision(1)),
                    characterLimit(metadata.getColumnTypeName(2), metadata.getPrecision(2)),
                    utf16);
        }
    }

    private static int characterLimit(String type, int precision) {
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "CHAR", "CHARACTER", "VARCHAR", "CHARACTER VARYING", "VARCHAR_IGNORECASE" ->
                    precision > 0 ? precision : UNBOUNDED;
            default -> UNBOUNDED;
        };
    }

    private record Limits(int namespace, int key, boolean utf16) {}
}
