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
                // SQLite defines secondary indexes separately. The primary key also supports
                // namespace lookups and binary key ranges with the default collation.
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
     * Lists keys under a prefix without a connection. SQLite's {@code LIKE} folds ASCII case and
     * no collation changes that, so the prefix is compared as bytes; the connection-aware overload
     * uses the {@code BINARY} key range on UTF-8 databases when a safe upper bound exists.
     */
    @Override
    public BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        return listKeysSql(namespacePath, keyPrefix == null ? "" : keyPrefix, null, limit, offset);
    }

    /**
     * Lists keys under a prefix on {@code connection}. Uses the {@code BINARY} key range on UTF-8
     * databases when the prefix has a safe upper bound, and otherwise keeps the byte comparison
     * fallback so literal prefix semantics are preserved.
     */
    @Override
    public BoundSql storeListKeys(
            Connection connection, String namespacePath, String keyPrefix, int limit, int offset) {
        String prefix = keyPrefix == null ? "" : keyPrefix;
        String upper = KeyPrefixes.upperBound(prefix);
        return upper != null && isUtf8(connection)
                ? listKeysSql(namespacePath, prefix, upper, limit, offset)
                : storeListKeys(namespacePath, keyPrefix, limit, offset);
    }

    private BoundSql listKeysSql(
            String namespace, String prefix, String upper, int limit, int offset) {
        String select = "SELECT item_key FROM " + storeTableName() + " WHERE namespace_path = ?";
        String page = " ORDER BY item_key LIMIT ? OFFSET ?";
        if (prefix.isEmpty()) {
            return new BoundSql(select + page, namespace, limit, offset);
        }
        if (upper != null) {
            return new BoundSql(
                    select
                            + " AND item_key COLLATE BINARY >= ? AND item_key COLLATE BINARY < ?"
                            + page,
                    namespace,
                    prefix,
                    upper,
                    limit,
                    offset);
        }
        // SQLite LIKE folds ASCII case; the fallback compares bytes instead.
        return new BoundSql(
                select + " AND instr(CAST(item_key AS BLOB), CAST(? AS BLOB)) = 1" + page,
                namespace,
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

    @Override
    public String durableName() {
        return "sqlite";
    }

    @Override
    public String durableInsertSql() {
        return "INSERT INTO durable_records(record_key,payload) VALUES (?,NULL) ON"
                + " CONFLICT(record_key) DO NOTHING";
    }

    @Override
    public String durablePartSql() {
        return "INSERT INTO durable_parts(record_key,part_key,payload) VALUES (?,?,?) ON"
                + " CONFLICT(record_key,part_key) DO UPDATE SET payload=excluded.payload";
    }

    @Override
    public String durableWorkSql() {
        return "INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload) VALUES"
                + " (?,?,?,?,?) ON CONFLICT(queue,record_key,work_id) DO UPDATE SET"
                + " ready_at=excluded.ready_at,payload=excluded.payload WHERE"
                + " durable_work.ready_at<>excluded.ready_at OR"
                + " durable_work.payload<>excluded.payload";
    }

    private static final String SQLITE_TIME =
            "CAST((julianday('now') - 2440587.5)*86400000 AS INTEGER)";

    @Override
    public boolean durableShared() {
        return false;
    }

    @Override
    public String durableClock() {
        return SQLITE_TIME;
    }

    @Override
    public void configureDurableConnection(java.sql.Connection c) throws java.sql.SQLException {
        try (var s = c.createStatement()) {
            s.execute("PRAGMA busy_timeout=10000");
            s.execute("PRAGMA synchronous=FULL");
        }
    }

    @Override
    public int durableIsolation(boolean writable) {
        return java.sql.Connection.TRANSACTION_NONE;
    }

    @Override
    public boolean durableLockReturnsClock() {
        return true;
    }

    @Override
    public String durableLockSql() {
        return "SELECT payload, " + SQLITE_TIME + " FROM durable_records WHERE record_key=?";
    }
}
