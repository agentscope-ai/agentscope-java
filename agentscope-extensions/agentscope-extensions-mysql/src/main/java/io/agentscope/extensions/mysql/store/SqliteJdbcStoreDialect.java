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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * SQLite dialect for {@link JdbcStore}. Requires SQLite 3.24 or newer for {@code ON CONFLICT
 * ... DO UPDATE} (UPSERT) support.
 *
 * <p>Key listings use the composite key range on UTF-8 databases when the prefix has a safe upper
 * bound, and keep the byte comparison fallback otherwise.
 */
public class SqliteJdbcStoreDialect implements JdbcStoreDialect {

    @Override
    public String getListKeysSql(String prefix) {
        // SQLite LIKE ignores ASCII case even with BINARY collation. Compare bytes
        // before paging so sibling directories cannot supply keys for mutations.
        return "SELECT item_key FROM %s WHERE namespace_path = ?"
                + " AND instr(CAST(item_key AS BLOB), CAST(? AS BLOB)) = 1"
                + " ORDER BY item_key LIMIT ? OFFSET ?";
    }

    @Override
    public String getListKeysSql(Connection connection, String prefix) {
        String literalPrefix = prefix == null ? "" : prefix;
        if (literalPrefix.isEmpty()) {
            return "SELECT item_key FROM %s WHERE namespace_path = ?"
                    + " ORDER BY item_key LIMIT ? OFFSET ?";
        }
        if (isUtf8(connection) && KeyPrefixes.upperBound(literalPrefix) != null) {
            return "SELECT item_key FROM %s WHERE namespace_path = ?"
                    + " AND item_key COLLATE BINARY >= ? AND item_key COLLATE BINARY < ?"
                    + " ORDER BY item_key LIMIT ? OFFSET ?";
        }
        return getListKeysSql(literalPrefix);
    }

    @Override
    public int bindListKeysAddress(
            PreparedStatement ps, Connection connection, String namespace, String prefix)
            throws SQLException {
        ps.setString(1, namespace);
        String literalPrefix = prefix == null ? "" : prefix;
        if (literalPrefix.isEmpty()) {
            return 2;
        }
        String upper = isUtf8(connection) ? KeyPrefixes.upperBound(literalPrefix) : null;
        if (upper != null) {
            ps.setString(2, literalPrefix);
            ps.setString(3, upper);
            return 4;
        }
        ps.setString(2, listKeysPrefixParameter(literalPrefix));
        return 3;
    }

    private static boolean isUtf8(Connection connection) {
        try (Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("PRAGMA encoding")) {
            return row.next() && "UTF-8".equals(row.getString(1));
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public String listKeysPrefixParameter(String prefix) {
        return prefix;
    }

    @Override
    public String getCreateTableSql() {
        return "CREATE TABLE IF NOT EXISTS %s ("
                + "  namespace_path TEXT    NOT NULL,"
                + "  item_key       TEXT    NOT NULL,"
                + "  value_json     TEXT    NOT NULL,"
                + "  version        INTEGER NOT NULL,"
                + "  updated_at     INTEGER NOT NULL,"
                + "  PRIMARY KEY (namespace_path, item_key)"
                + ")";
    }

    @Override
    public String getUpsertSql() {
        return "INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)"
                + " VALUES (?, ?, ?, 1, ?)"
                + " ON CONFLICT(namespace_path, item_key) DO UPDATE SET"
                + "   value_json = excluded.value_json,"
                + "   version    = version + 1,"
                + "   updated_at = excluded.updated_at";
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
