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
package io.agentscope.extensions.jdbc.dialect.vendor;

import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.dialect.BoundSql;
import io.agentscope.harness.agent.filesystem.remote.store.KeyPrefixes;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/**
 * SQLite dialect.
 *
 * <p>Uses SQLite-native {@code TEXT}/{@code INTEGER} types. UPSERT uses
 * {@code ON CONFLICT DO UPDATE} (requires SQLite 3.24+). Table-existence check
 * uses {@code sqlite_master}.
 *
 * @author shanhongyu
 */
public class SqliteDialect extends AbstractJdbcDialect {

    // ------------------------------------------------------------------
    //  StoreDialect
    // ------------------------------------------------------------------

    @Override
    public List<String> storeCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + storeTableName()
                        + " ("
                        + "  namespace_path TEXT    NOT NULL,"
                        + "  item_key       TEXT    NOT NULL,"
                        + "  value_json     TEXT    NOT NULL,"
                        + "  version        INTEGER NOT NULL,"
                        + "  updated_at     INTEGER NOT NULL,"
                        + "  PRIMARY KEY (namespace_path, item_key)"
                        + ")",
                // SQLite cannot express a secondary index inside CREATE TABLE; without it,
                // the LIKE prefix search degrades to a full table scan.
                "CREATE INDEX IF NOT EXISTS "
                        + storeTableName()
                        + "_namespace_idx ON "
                        + storeTableName()
                        + " (namespace_path)");
    }

    @Override
    public BoundSql storeUpsert(String namespacePath, String key, String json, long timestamp) {
        return new BoundSql(
                "INSERT INTO "
                        + storeTableName()
                        + " (namespace_path, item_key, value_json, version, updated_at)"
                        + " VALUES (?, ?, ?, 1, ?)"
                        + " ON CONFLICT(namespace_path, item_key) DO UPDATE SET"
                        + "   value_json = excluded.value_json,"
                        + "   version    = version + 1,"
                        + "   updated_at = excluded.updated_at",
                namespacePath,
                key,
                json,
                timestamp);
    }

    /**
     * SQLite's {@code LIKE} folds ASCII case and no collation changes that, so the prefix is
     * compared as bytes, including embedded NULs, before pagination. Without a connection the
     * database encoding is unknown, so this keeps the byte comparison; the connection-aware
     * overload uses the key range on UTF-8 databases.
     */
    @Override
    public BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        return listKeysSql(namespacePath, keyPrefix, limit, offset, false);
    }

    @Override
    public BoundSql storeListKeys(
            Connection connection, String namespacePath, String keyPrefix, int limit, int offset) {
        return listKeysSql(namespacePath, keyPrefix, limit, offset, isUtf8(connection));
    }

    private BoundSql listKeysSql(
            String namespacePath, String keyPrefix, int limit, int offset, boolean utf8) {
        String prefix = keyPrefix == null ? "" : keyPrefix;
        if (prefix.isEmpty()) {
            return new BoundSql(
                    "SELECT item_key FROM "
                            + storeTableName()
                            + " WHERE namespace_path = ? ORDER BY item_key LIMIT ? OFFSET ?",
                    namespacePath,
                    limit,
                    offset);
        }
        String upper = utf8 ? KeyPrefixes.upperBound(prefix) : null;
        if (upper != null) {
            return new BoundSql(
                    "SELECT item_key FROM "
                            + storeTableName()
                            + " WHERE namespace_path = ?"
                            + " AND item_key COLLATE BINARY >= ?"
                            + " AND item_key COLLATE BINARY < ?"
                            + " ORDER BY item_key LIMIT ? OFFSET ?",
                    namespacePath,
                    prefix,
                    upper,
                    limit,
                    offset);
        }
        return new BoundSql(
                "SELECT item_key FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ?"
                        + " AND instr(CAST(item_key AS BLOB), CAST(? AS BLOB)) = 1"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                namespacePath,
                prefix,
                limit,
                offset);
    }

    private static boolean isUtf8(Connection connection) {
        try (Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("PRAGMA encoding")) {
            return row.next() && "UTF-8".equals(row.getString(1));
        } catch (SQLException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    //  SessionStateDialect
    // ------------------------------------------------------------------

    @Override
    public List<String> sessionStateCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + sessionStateTableName()
                        + " ("
                        + "  session_id  TEXT    NOT NULL,"
                        + "  state_key   TEXT    NOT NULL,"
                        + "  item_index  INTEGER NOT NULL DEFAULT 0,"
                        + "  state_data  TEXT    NOT NULL,"
                        + "  version     INTEGER NOT NULL DEFAULT 0,"
                        + "  created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (session_id, state_key, item_index)"
                        + ")",
                "CREATE INDEX IF NOT EXISTS "
                        + sessionStateTableName()
                        + "_session_idx ON "
                        + sessionStateTableName()
                        + " (session_id)");
    }

    @Override
    public BoundSql sessionStateUpsert(
            String sessionId, String stateKey, int itemIndex, String stateData) {
        return new BoundSql(
                "INSERT INTO "
                        + sessionStateTableName()
                        + " (session_id, state_key, item_index, state_data, version)"
                        + " VALUES (?, ?, ?, ?, 1)"
                        + " ON CONFLICT(session_id, state_key, item_index) DO UPDATE SET"
                        + "   state_data = excluded.state_data,"
                        + "   version    = version + 1",
                sessionId,
                stateKey,
                itemIndex,
                stateData);
    }

    // ------------------------------------------------------------------
    //  SnapshotDialect
    // ------------------------------------------------------------------

    @Override
    public List<String> snapshotCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + snapshotTableName()
                        + " ("
                        + "  snapshot_id TEXT NOT NULL PRIMARY KEY, "
                        + "  data BLOB NOT NULL, "
                        + "  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ")");
    }

    @Override
    public BoundSql snapshotUpsert(String snapshotId, InputStream data) {
        return new BoundSql(
                "INSERT INTO "
                        + snapshotTableName()
                        + " (snapshot_id, data) VALUES (?, ?)"
                        + " ON CONFLICT(snapshot_id) DO UPDATE SET"
                        + "   data = excluded.data, created_at = CURRENT_TIMESTAMP",
                snapshotId,
                data);
    }

    // ------------------------------------------------------------------
    //  SkillDialect / SkillResourcesDialect
    // ------------------------------------------------------------------

    /**
     * Skill tables translated to SQLite types: {@code INTEGER PRIMARY KEY AUTOINCREMENT} id
     * (required for {@code RETURN_GENERATED_KEYS} via {@code last_insert_rowid()}),
     * {@code TEXT} payloads, cascading FK. SQLite only enforces foreign keys when the
     * caller enables {@code PRAGMA foreign_keys} per connection, so repositories delete
     * resources explicitly; the cascade stays as a second line of defense. The skill table
     * carries the {@code namespace} column with {@code UNIQUE(namespace, name)}.
     */
    @Override
    public List<String> skillCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillTableName()
                        + " ("
                        + "  id            INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "  namespace     VARCHAR(64) NOT NULL DEFAULT 'default',"
                        + "  name          TEXT NOT NULL,"
                        + "  description   TEXT NOT NULL,"
                        + "  skill_content TEXT NOT NULL,"
                        + "  source        TEXT NOT NULL,"
                        + "  metadata_json TEXT NULL,"
                        + "  created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  CONSTRAINT uk_namespace_name UNIQUE (namespace, name)"
                        + ")");
    }

    @Override
    public List<String> skillResourcesCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillResourcesTableName()
                        + " ("
                        + "  id               INTEGER NOT NULL,"
                        + "  namespace        VARCHAR(64)  NOT NULL DEFAULT 'default',"
                        + "  resource_path    TEXT NOT NULL,"
                        + "  resource_content TEXT NOT NULL,"
                        + "  created_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (id, resource_path),"
                        + "  FOREIGN KEY (id) REFERENCES "
                        + skillTableName()
                        + "(id) ON DELETE CASCADE"
                        + ")",
                // SQLite cannot express a secondary index inside CREATE TABLE; without it,
                // the namespace-scoped bulk resource statements full-scan the shared table.
                "CREATE INDEX IF NOT EXISTS "
                        + skillResourcesTableName()
                        + "_namespace_idx ON "
                        + skillResourcesTableName()
                        + " (namespace)");
    }

    // ------------------------------------------------------------------
    //  Detection
    // ------------------------------------------------------------------

    @Override
    public boolean supports(DatabaseMetaData metaData) throws SQLException {
        return metaData.getDatabaseProductName().toLowerCase(Locale.ROOT).contains("sqlite");
    }
}
