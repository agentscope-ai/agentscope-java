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
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

/**
 * H2 dialect.
 *
 * <p>Uses {@code CLOB} for large text columns and {@code MERGE INTO} for UPSERT.
 * All other business SQL inherits ANSI defaults.
 *
 * @author shanhongyu
 */
public class H2Dialect extends AbstractJdbcDialect {

    // ------------------------------------------------------------------
    //  StoreDialect
    // ------------------------------------------------------------------

    @Override
    public String storeBatchKeyParameter() {
        return "CAST(? AS VARCHAR)";
    }

    @Override
    public BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        return new BoundSql(
                "SELECT item_key FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ? AND item_key LIKE ? ESCAPE '"
                        + storeLikeEscapeChar()
                        + "' AND INSTR(item_key, ?) = 1 ORDER BY item_key LIMIT ? OFFSET ?",
                namespacePath,
                likePattern(keyPrefix),
                keyPrefix,
                limit,
                offset);
    }

    @Override
    public List<String> storeCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + storeTableName()
                        + " ("
                        + "  namespace_path VARCHAR(2048) NOT NULL,"
                        + "  item_key       VARCHAR(2048) NOT NULL,"
                        + "  value_json     CLOB          NOT NULL,"
                        + "  version        BIGINT        NOT NULL,"
                        + "  updated_at     BIGINT        NOT NULL,"
                        + "  PRIMARY KEY (namespace_path, item_key)"
                        + ")",
                // H2 cannot express a secondary index inside CREATE TABLE.
                "CREATE INDEX IF NOT EXISTS "
                        + storeTableName()
                        + "_namespace_idx ON "
                        + storeTableName()
                        + " (namespace_path)");
    }

    @Override
    public BoundSql storeUpsert(String namespacePath, String key, String json, long timestamp) {
        return new BoundSql(
                "MERGE INTO "
                        + storeTableName()
                        + " AS t USING (VALUES (?, ?, ?, ?)) AS s(np, ik, vj, ts)"
                        + " ON t.namespace_path = s.np AND t.item_key = s.ik"
                        + " WHEN MATCHED THEN UPDATE SET"
                        + "   value_json = s.vj, version = t.version + 1, updated_at = s.ts"
                        + " WHEN NOT MATCHED THEN INSERT"
                        + "   (namespace_path, item_key, value_json, version, updated_at)"
                        + "   VALUES (s.np, s.ik, s.vj, 1, s.ts)",
                namespacePath,
                key,
                json,
                timestamp);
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
                        + "  session_id  VARCHAR(255) NOT NULL,"
                        + "  state_key   VARCHAR(255) NOT NULL,"
                        + "  item_index  INT          NOT NULL DEFAULT 0,"
                        + "  state_data  CLOB         NOT NULL,"
                        + "  version     BIGINT       NOT NULL DEFAULT 0,"
                        + "  created_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (session_id, state_key, item_index)"
                        + ")",
                // H2 cannot express a secondary index inside CREATE TABLE.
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
                "MERGE INTO "
                        + sessionStateTableName()
                        + " AS t USING (VALUES (?, ?, ?, ?)) AS s(sid, sk, ii, sd)"
                        + " ON t.session_id = s.sid AND t.state_key = s.sk AND t.item_index = s.ii"
                        + " WHEN MATCHED THEN UPDATE SET state_data = s.sd, version = t.version + 1"
                        + " WHEN NOT MATCHED THEN INSERT"
                        + "   (session_id, state_key, item_index, state_data, version)"
                        + "   VALUES (s.sid, s.sk, s.ii, s.sd, 1)",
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
                        + "  snapshot_id VARCHAR(512) NOT NULL PRIMARY KEY, "
                        + "  data BLOB NOT NULL, "
                        + "  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ")");
    }

    @Override
    public BoundSql snapshotUpsert(String snapshotId, InputStream data) {
        return new BoundSql(
                "MERGE INTO "
                        + snapshotTableName()
                        + " AS t USING (VALUES (?, CAST(? AS BLOB))) AS s(sid, dat)"
                        + " ON t.snapshot_id = s.sid"
                        + " WHEN MATCHED THEN UPDATE SET"
                        + "   data = s.dat, created_at = CURRENT_TIMESTAMP"
                        + " WHEN NOT MATCHED THEN INSERT"
                        + "   (snapshot_id, data, created_at)"
                        + "   VALUES (s.sid, s.dat, CURRENT_TIMESTAMP)",
                snapshotId,
                data);
    }

    // ------------------------------------------------------------------
    //  SkillDialect / SkillResourcesDialect
    // ------------------------------------------------------------------

    /**
     * Skill tables ported from the deprecated skill-mysql-repository module, translated to
     * H2 types: {@code CLOB} for text payloads, {@code AUTO_INCREMENT} identity id, FK with
     * cascade delete. The {@code namespace} column partitions names through
     * {@code UNIQUE(namespace, name)}. {@code metadata_json} is declared nullable so rows written before the
     * column existed still validate — but the column itself is required: schema validation
     * compares declared columns, so a legacy table lacking it needs
     * {@code ALTER TABLE ... ADD COLUMN metadata_json CLOB} first (see {@link
     * io.agentscope.extensions.jdbc.dialect.table.SkillDialect}).
     */
    @Override
    public List<String> skillCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillTableName()
                        + " ("
                        + "  id            BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "  namespace     VARCHAR(64) NOT NULL DEFAULT 'default',"
                        + "  name          VARCHAR(255) NOT NULL,"
                        + "  description   CLOB         NOT NULL,"
                        + "  skill_content CLOB         NOT NULL,"
                        + "  source        VARCHAR(255) NOT NULL,"
                        + "  metadata_json CLOB,"
                        + "  created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + "    ON UPDATE CURRENT_TIMESTAMP,"
                        + "  CONSTRAINT uk_namespace_name UNIQUE (namespace, name)"
                        + ")");
    }

    @Override
    public List<String> skillResourcesCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillResourcesTableName()
                        + " ("
                        + "  id               BIGINT       NOT NULL,"
                        + "  namespace        VARCHAR(64)  NOT NULL DEFAULT 'default',"
                        + "  resource_path    VARCHAR(500) NOT NULL,"
                        + "  resource_content CLOB         NOT NULL,"
                        + "  created_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + "    ON UPDATE CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (id, resource_path),"
                        + "  FOREIGN KEY (id) REFERENCES "
                        + skillTableName()
                        + "(id) ON DELETE CASCADE"
                        + ")",
                // H2 cannot express a secondary index inside CREATE TABLE; without it, the
                // namespace-scoped bulk resource statements full-scan the shared table.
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
        return metaData.getDatabaseProductName().toLowerCase(Locale.ROOT).contains("h2");
    }

    @Override
    public String durableName() {
        return "h2";
    }

    @Override
    public boolean durableShared() {
        return false;
    }

    @Override
    public int durableIsolation(boolean writable) {
        // REPEATABLE READ does not pin unread tables to the original snapshot.
        return writable
                ? Connection.TRANSACTION_READ_COMMITTED
                : Connection.TRANSACTION_SERIALIZABLE;
    }

    @Override
    public String durableQueueKey(String column) {
        return durableOrderedKey(column);
    }

    @Override
    public String durableClock() {
        // CURRENT_TIMESTAMP is fixed at transaction start in regular mode.
        return "DATEDIFF('MILLISECOND',TIMESTAMP WITH TIME ZONE '1970-01-01"
                + " 00:00:00+00',(SELECT EXECUTING_STATEMENT_START FROM INFORMATION_SCHEMA.SESSIONS"
                + " WHERE SESSION_ID=SESSION_ID()))";
    }

    @Override
    public String durableOrderedKey(String key) {
        return "STRINGTOUTF8(" + key + ")";
    }

    @Override
    public String durableBound() {
        return "STRINGTOUTF8(?)";
    }

    @Override
    public String durablePartSql() {
        return "MERGE INTO durable_parts(record_key,part_key,payload) KEY(record_key,part_key)"
                + " VALUES (?,?,?)";
    }

    @Override
    public String durableWorkSql() {
        return "MERGE INTO durable_work(queue,record_key,work_id,ready_at,payload)"
                + " KEY(queue,record_key,work_id) VALUES (?,?,?,?,?)";
    }

    @Override
    public String durableInsertSql() {
        // H2 locks an existing row and updates only the supplied column, preserving payload.
        return "MERGE INTO durable_records(record_key) KEY(record_key) VALUES (?)";
    }
}
