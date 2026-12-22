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

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** MySQL / MariaDB dialect for {@link JdbcStore}. */
public class MysqlJdbcStoreDialect implements JdbcStoreDialect {

    @Override
    public ListKeysQuery listKeysQuery(Connection connection, String namespace, String prefix) {
        // Pass UTF-8 bytes so the connection charset cannot replace unrepresentable characters.
        return new ListKeysQuery(
                "SELECT "
                        + utf8Projection("item_key")
                        + " FROM %s WHERE namespace_path = "
                        + utf8Text("?")
                        + " AND item_key LIKE "
                        + utf8Text("?")
                        + " COLLATE utf8mb4_bin ESCAPE '"
                        + getLikeEscapeChar()
                        + "' ORDER BY item_key LIMIT ? OFFSET ?",
                namespace.getBytes(StandardCharsets.UTF_8),
                listKeysPrefixParameter(prefix).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String listedKey(ResultSet row) throws SQLException {
        return readUtf8(row, 1);
    }

    @Override
    public String batchSql(String table, String requests) {
        return "SELECT requested.request_index, "
                + utf8Projection("item.value_json")
                + ", item.version FROM "
                + table
                + " AS item JOIN ("
                + requests
                + ") AS requested ON item.item_key = "
                + utf8ComparisonValue("requested.item_key")
                + " WHERE item.namespace_path = "
                + utf8ComparisonValue("?");
    }

    @Override
    public void bindBatchParameters(PreparedStatement ps, List<String> parameters)
            throws SQLException {
        int index = 1;
        for (String parameter : parameters) {
            bindUtf8(ps, index++, parameter);
        }
    }

    @Override
    public String batchResultJson(ResultSet row) throws SQLException {
        return readUtf8(row, 2);
    }

    private static void bindUtf8(PreparedStatement ps, int index, String value)
            throws SQLException {
        ps.setBytes(index, value == null ? null : value.getBytes(StandardCharsets.UTF_8));
    }

    private static String utf8Text(String binaryExpression) {
        return "CONVERT(CAST(" + binaryExpression + " AS BINARY) USING utf8mb4)";
    }

    private static String utf8ComparisonValue(String binaryExpression) {
        // JSON_UNQUOTE makes the value coercible, so the indexed column's collation wins,
        // including for legacy columns that are not utf8mb4_bin.
        return "JSON_UNQUOTE(JSON_QUOTE(" + utf8Text(binaryExpression) + "))";
    }

    private static String utf8Projection(String column) {
        return "CAST(CONVERT(" + column + " USING utf8mb4) AS BINARY)";
    }

    private static String readUtf8(ResultSet row, int column) throws SQLException {
        // A binary projection bypasses character_set_results, even for a lossy connection.
        byte[] bytes = row.getBytes(column);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public String getCreateTableSql() {
        // Keep the composite primary key under InnoDB's utf8mb4 3072-byte limit.
        // The key columns pin a binary collation: utf8mb4's default collation is
        // case-insensitive (utf8mb4_0900_ai_ci on MySQL 8.0+, utf8mb4_general_ci on 5.7 and
        // MariaDB), which makes "README.md" and "readme.md" collide on the primary key so the
        // second put silently overwrites the first. Payload columns keep the table default.
        return "CREATE TABLE IF NOT EXISTS %s ("
                + "  namespace_path VARCHAR(512)  COLLATE utf8mb4_bin NOT NULL,"
                + "  item_key       VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL,"
                + "  value_json     LONGTEXT      NOT NULL,"
                + "  version        BIGINT        NOT NULL,"
                + "  updated_at     BIGINT        NOT NULL,"
                + "  PRIMARY KEY (namespace_path, item_key)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    }

    @Override
    public String getUpsertSql() {
        return "INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)"
                + " VALUES (?, ?, ?, 1, ?)"
                + " ON DUPLICATE KEY UPDATE"
                + "   value_json = VALUES(value_json),"
                + "   version    = version + 1,"
                + "   updated_at = VALUES(updated_at)";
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
