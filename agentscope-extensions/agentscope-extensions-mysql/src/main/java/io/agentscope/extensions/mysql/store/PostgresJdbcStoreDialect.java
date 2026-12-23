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

import io.agentscope.harness.agent.filesystem.remote.store.KeyPrefixes;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import javax.sql.DataSource;

/** PostgreSQL dialect for {@link JdbcStore}. */
public class PostgresJdbcStoreDialect implements JdbcStoreDialect {

    private static final String PREFIX_KEY = "item_key::text COLLATE pg_catalog.\"C\"";

    private final boolean postgresql;

    public PostgresJdbcStoreDialect() {
        this(true);
    }

    PostgresJdbcStoreDialect(boolean postgresql) {
        this.postgresql = postgresql;
    }

    @Override
    public boolean requiresPointReadsForBatch(DataSource dataSource, String table) {
        if (!postgresql) {
            return false;
        }
        if (table == null || !JdbcStore.VALID_TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("Invalid store table name: " + table);
        }
        // A projected parameter can select a different equality operator than a point parameter.
        // Only batch built-in text types, regardless of the connection's search path.
        try (var conn = dataSource.getConnection();
                var query =
                        conn.prepareStatement(
                                """
                                SELECT a.atttypid NOT IN ('pg_catalog.varchar'::pg_catalog.regtype,
                                                         'pg_catalog.text'::pg_catalog.regtype)
                                FROM pg_catalog.pg_attribute a
                                WHERE a.attrelid = pg_catalog.to_regclass(?)
                                    AND a.attname = 'item_key' AND NOT a.attisdropped
                                """)) {
            query.setString(1, table);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Store table or key column does not exist: " + table);
                }
                return rows.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read key type for " + table, e);
        }
    }

    @Override
    public ListKeysQuery listKeysQuery(Connection connection, String namespace, String prefix)
            throws SQLException {
        String keyPrefix = prefix == null ? "" : prefix;
        if (!postgresql) {
            return JdbcStoreDialect.super.listKeysQuery(connection, namespace, keyPrefix);
        }
        String select = "SELECT item_key FROM %s WHERE namespace_path = ?";
        String page = " ORDER BY item_key LIMIT ? OFFSET ?";
        if (keyPrefix.isEmpty()) {
            return new ListKeysQuery(select + page, namespace);
        }
        String upper = KeyPrefixes.upperBound(keyPrefix);
        // Unicode ranges need a UTF-8 server and a client that can send the upper bound losslessly.
        if (upper != null
                && (keyPrefix.charAt(keyPrefix.length() - 1) < 0x7f || isUtf8(connection))) {
            return new ListKeysQuery(
                    select + " AND " + PREFIX_KEY + " >= ? AND " + PREFIX_KEY + " < ?" + page,
                    namespace,
                    keyPrefix,
                    upper);
        }
        return new ListKeysQuery(
                select
                        + " AND "
                        + PREFIX_KEY
                        + " LIKE ? ESCAPE '"
                        + getLikeEscapeChar()
                        + "'"
                        + page,
                namespace,
                listKeysPrefixParameter(keyPrefix));
    }

    private static boolean isUtf8(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
                var row =
                        statement.executeQuery(
                                "SELECT current_setting('server_encoding') = 'UTF8'"
                                        + " AND current_setting('client_encoding') = 'UTF8'")) {
            return row.next() && row.getBoolean(1);
        }
    }

    @Override
    public String getCreateTableSql() {
        return "CREATE TABLE IF NOT EXISTS %s" + STORE_COLUMNS;
    }

    private static final String STORE_COLUMNS =
            " ("
                    + "  namespace_path VARCHAR(2048) NOT NULL,"
                    + "  item_key       VARCHAR(255)  NOT NULL,"
                    + "  value_json     TEXT          NOT NULL,"
                    + "  version        BIGINT        NOT NULL,"
                    + "  updated_at     BIGINT        NOT NULL,"
                    + "  PRIMARY KEY (namespace_path, item_key)"
                    + ")";

    @Override
    public void initializeSchema(Statement statement, String tableName) throws SQLException {
        if (!JdbcStore.VALID_TABLE_NAME.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid store table name: " + tableName);
        }
        if (!postgresql
                || !getCreateTableSql().equals("CREATE TABLE IF NOT EXISTS %s" + STORE_COLUMNS)) {
            JdbcStoreDialect.super.initializeSchema(statement, tableName);
            return;
        }
        bootstrapStore(statement, tableName);
    }

    private static void bootstrapStore(Statement statement, String tableName) throws SQLException {
        Connection connection = statement.getConnection();
        for (int attempt = 0; ; attempt++) {
            boolean autoCommit = connection.getAutoCommit();
            var savepoint = autoCommit ? null : connection.setSavepoint();
            if (autoCommit) {
                connection.setAutoCommit(false);
            }
            boolean creating = false;
            try {
                StoreTable table = findStoreTable(connection, tableName);
                if (!table.exists()) {
                    // Plain CREATE ensures only the creator adds the prefix index.
                    creating = true;
                    statement.execute("CREATE TABLE " + table.name() + STORE_COLUMNS);
                    creating = false;
                    statement.execute(
                            "CREATE INDEX ON "
                                    + table.name()
                                    + " (namespace_path, ("
                                    + PREFIX_KEY
                                    + "))");
                }
                if (autoCommit) {
                    connection.commit();
                } else {
                    connection.releaseSavepoint(savepoint);
                }
            } catch (SQLException failure) {
                try {
                    if (autoCommit) {
                        connection.rollback();
                        connection.setAutoCommit(true);
                    } else {
                        connection.rollback(savepoint);
                        connection.releaseSavepoint(savepoint);
                    }
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    throw failure;
                }
                String state = failure.getSQLState();
                if (attempt == 0 && creating && ("42P07".equals(state) || "23505".equals(state))) {
                    // Retry after rollback so the winner's committed table is visible.
                    continue;
                }
                throw failure;
            }
            if (autoCommit) {
                connection.setAutoCommit(true);
            }
            return;
        }
    }

    private record StoreTable(String name, boolean exists) {}

    private static StoreTable findStoreTable(Connection connection, String tableName)
            throws SQLException {
        // Read the catalog directly so a retry does not reuse a cached relation-name miss.
        try (var statement =
                connection.prepareStatement(
                        """
                                SELECT pg_catalog.quote_ident(n.nspname) || '.'
                                        || pg_catalog.quote_ident(t.relname),
                                    EXISTS (SELECT 1 FROM pg_catalog.pg_class c
                                        WHERE c.relnamespace = n.oid AND c.relname = t.relname)
                                FROM pg_catalog.pg_namespace n
                                CROSS JOIN (SELECT CAST(? AS pg_catalog.name) AS relname) t
                                WHERE n.nspname = pg_catalog.current_schema()
                        """)) {
            statement.setString(1, tableName.toLowerCase(Locale.ROOT));
            try (var row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("No schema selected to create " + tableName);
                }
                return new StoreTable(row.getString(1), row.getBoolean(2));
            }
        }
    }

    @Override
    public String getUpsertSql() {
        return "INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)"
                + " VALUES (?, ?, ?, 1, ?)"
                + " ON CONFLICT (namespace_path, item_key) DO UPDATE SET"
                + "   value_json = EXCLUDED.value_json,"
                + "   version    = %1$s.version + 1,"
                + "   updated_at = EXCLUDED.updated_at";
    }

    @Override
    public String getInsertSql() {
        return "INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)"
                + " VALUES (?, ?, ?, 1, ?)";
    }

    @Override
    public String getCasUpdateSql() {
        return "UPDATE %s SET value_json = ?, version = version + 1, updated_at = ?"
                + " WHERE namespace_path = ? AND item_key = ? AND version = ?";
    }
}
