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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * PostgreSQL dialect for {@link JdbcStore}.
 *
 * <p>Key listings use a bytewise range predicate when the prefix has an ASCII successor, keeping
 * both key bounds in the index condition even when PostgreSQL reuses a generic prepared plan when
 * the table has the matching expression index
 * {@code (namespace_path, (item_key::text) COLLATE pg_catalog."C")}. Prefixes without such a
 * bound fall back to the escaped {@code LIKE} predicate.
 */
public class PostgresJdbcStoreDialect implements JdbcStoreDialect {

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
        // A projected parameter can resolve to text; a point predicate can infer citext.
        try (var conn = dataSource.getConnection();
                var stmt = conn.createStatement();
                var rows = stmt.executeQuery("SELECT item_key FROM " + table + " WHERE 1=0")) {
            return "citext".equals(rows.getMetaData().getColumnTypeName(1));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read key type for " + table, e);
        }
    }

    @Override
    public String getListKeysSql(String prefix) {
        if (!postgresql) {
            return JdbcStoreDialect.super.getListKeysSql(prefix);
        }
        String literalPrefix = prefix == null ? "" : prefix;
        if (literalPrefix.isEmpty()) {
            return "SELECT item_key FROM %s WHERE namespace_path = ?"
                    + " ORDER BY item_key LIMIT ? OFFSET ?";
        }
        if (prefixUpperBound(literalPrefix) != null) {
            return "SELECT item_key FROM %s WHERE namespace_path = ?"
                    + " AND item_key::text COLLATE pg_catalog.\"C\" >= ?"
                    + " AND item_key::text COLLATE pg_catalog.\"C\" < ?"
                    + " ORDER BY item_key LIMIT ? OFFSET ?";
        }
        return "SELECT item_key FROM %s WHERE namespace_path = ?"
                + " AND item_key::text COLLATE pg_catalog.\"C\" LIKE ? ESCAPE '"
                + getLikeEscapeChar()
                + "'"
                + " ORDER BY item_key LIMIT ? OFFSET ?";
    }

    @Override
    public int bindListKeysAddress(PreparedStatement ps, String namespace, String prefix)
            throws SQLException {
        if (!postgresql) {
            return JdbcStoreDialect.super.bindListKeysAddress(ps, namespace, prefix);
        }
        ps.setString(1, namespace);
        String literalPrefix = prefix == null ? "" : prefix;
        if (literalPrefix.isEmpty()) {
            return 2;
        }
        String upper = prefixUpperBound(literalPrefix);
        if (upper != null) {
            ps.setString(2, literalPrefix);
            ps.setString(3, upper);
            return 4;
        }
        ps.setString(2, listKeysPrefixParameter(literalPrefix));
        return 3;
    }

    /**
     * Exclusive upper bound for the bytewise prefix range, or {@code null} when the bound would
     * end in a non-ASCII character that not every server encoding can represent.
     */
    private static String prefixUpperBound(String prefix) {
        String upper = KeyPrefixes.upperBound(prefix);
        return upper != null && upper.charAt(upper.length() - 1) < 0x80 ? upper : null;
    }

    @Override
    public String getCreateTableSql() {
        return "CREATE TABLE IF NOT EXISTS %s ("
                + "  namespace_path VARCHAR(2048) NOT NULL,"
                + "  item_key       VARCHAR(255)  NOT NULL,"
                + "  value_json     TEXT          NOT NULL,"
                + "  version        BIGINT        NOT NULL,"
                + "  updated_at     BIGINT        NOT NULL,"
                + "  PRIMARY KEY (namespace_path, item_key)"
                + ")";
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
