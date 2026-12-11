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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** MySQL / MariaDB dialect for {@link JdbcStore}. */
public class MysqlJdbcStoreDialect implements JdbcStoreDialect {

    @Override
    public BatchSelect batchSelect(String table, String namespacePath, List<String> keys) {
        // A PAD SPACE comparison can match a different stored spelling. Map back by
        // request index so even connection result transcoding cannot change the key.
        List<String> parameters = new ArrayList<>(keys.size() + 1);
        var seen = new HashSet<String>();
        var requests = new StringBuilder("SELECT 0 AS request_index, ? AS item_key");
        parameters.add(keys.get(0));
        seen.add(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            if (seen.add(keys.get(i))) {
                requests.append(" UNION ALL SELECT ").append(i).append(", ?");
                parameters.add(keys.get(i));
            }
        }
        String sql =
                "SELECT requested.request_index, item.value_json, item.version FROM "
                        + table
                        + " AS item JOIN ("
                        + requests
                        + ") AS requested ON item.item_key = requested.item_key"
                        + " WHERE item.namespace_path = ?";
        parameters.add(namespacePath);
        return new BatchSelect(sql, parameters);
    }

    @Override
    public String batchResultKey(ResultSet row, List<String> keys) throws SQLException {
        return keys.get(row.getInt(1));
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
