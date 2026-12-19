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
import io.agentscope.harness.agent.sandbox.SandboxLease;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PostgreSQL dialect — the ANSI baseline.
 *
 * <p>Business SQL inherits ANSI defaults from the table-domain interfaces. Only
 * create-table DDL and UPSERT syntax (which use PostgreSQL-specific {@code ON CONFLICT}
 * and types like {@code TEXT}/{@code BYTEA}) are overridden.
 *
 * @author shanhongyu
 */
public class PostgresDialect extends AbstractJdbcDialect {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresDialect.class);

    // ------------------------------------------------------------------
    //  StoreDialect
    // ------------------------------------------------------------------

    @Override
    public List<String> storeCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + storeTableName()
                        + " ("
                        + "  namespace_path VARCHAR(2048) NOT NULL,"
                        + "  item_key       VARCHAR(2048) NOT NULL,"
                        + "  value_json     TEXT          NOT NULL,"
                        + "  version        BIGINT        NOT NULL,"
                        + "  updated_at     BIGINT        NOT NULL,"
                        + "  PRIMARY KEY (namespace_path, item_key)"
                        + ")",
                // PostgreSQL cannot express a secondary index inside CREATE TABLE.
                "CREATE INDEX IF NOT EXISTS "
                        + storeTableName()
                        + "_namespace_idx ON "
                        + storeTableName()
                        + " (namespace_path)");
    }

    @Override
    public BoundSql storeUpsert(String namespacePath, String key, String json, long timestamp) {
        String table = storeTableName();
        return new BoundSql(
                "INSERT INTO "
                        + table
                        + " (namespace_path, item_key, value_json, version, updated_at)"
                        + " VALUES (?, ?, ?, 1, ?)"
                        + " ON CONFLICT (namespace_path, item_key) DO UPDATE SET"
                        + "   value_json = EXCLUDED.value_json,"
                        + "   version    = "
                        + table
                        + ".version + 1,"
                        + "   updated_at = EXCLUDED.updated_at",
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
                        + "  state_data  TEXT         NOT NULL,"
                        + "  version     BIGINT       NOT NULL DEFAULT 0,"
                        + "  created_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (session_id, state_key, item_index)"
                        + ")",
                // PostgreSQL cannot express a secondary index inside CREATE TABLE.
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
                        + " ON CONFLICT (session_id, state_key, item_index) DO UPDATE SET"
                        + "   state_data = EXCLUDED.state_data,"
                        + "   version    = "
                        + sessionStateTableName()
                        + ".version + 1",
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
                        + "  data BYTEA NOT NULL, "
                        + "  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ")");
    }

    @Override
    public BoundSql snapshotUpsert(String snapshotId, InputStream data) {
        return new BoundSql(
                "INSERT INTO "
                        + snapshotTableName()
                        + " (snapshot_id, data) VALUES (?, ?)"
                        + " ON CONFLICT (snapshot_id) DO UPDATE SET"
                        + "   data = EXCLUDED.data, created_at = CURRENT_TIMESTAMP",
                snapshotId,
                data);
    }

    // ------------------------------------------------------------------
    //  SkillDialect / SkillResourcesDialect
    // ------------------------------------------------------------------

    /**
     * Skill tables ported verbatim from the deprecated skill-postgresql-repository module:
     * {@code BIGSERIAL} id, {@code TEXT} payloads, cascading FK. The skill table carries
     * the {@code namespace} column with {@code UNIQUE(namespace, name)}. Only the table
     * names are resolved through the dialect instead of a hard-coded {@code schema.table}
     * prefix — tables now live in the connection's current schema, like the base tables.
     */
    @Override
    public List<String> skillCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillTableName()
                        + " ("
                        + "  id            BIGSERIAL PRIMARY KEY,"
                        + "  namespace     VARCHAR(64) NOT NULL DEFAULT 'default',"
                        + "  name          VARCHAR(255) NOT NULL,"
                        + "  description   TEXT NOT NULL,"
                        + "  skill_content TEXT NOT NULL,"
                        + "  source        VARCHAR(255) NOT NULL,"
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
                        + "  id               BIGINT NOT NULL,"
                        + "  namespace        VARCHAR(64)  NOT NULL DEFAULT 'default',"
                        + "  resource_path    VARCHAR(500) NOT NULL,"
                        + "  resource_content TEXT NOT NULL,"
                        + "  created_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (id, resource_path),"
                        + "  FOREIGN KEY (id) REFERENCES "
                        + skillTableName()
                        + "(id) ON DELETE CASCADE"
                        + ")",
                // PostgreSQL cannot express a secondary index inside CREATE TABLE; without
                // it, the namespace-scoped bulk resource statements full-scan the shared
                // table.
                "CREATE INDEX IF NOT EXISTS "
                        + skillResourcesTableName()
                        + "_namespace_idx ON "
                        + skillResourcesTableName()
                        + " (namespace)");
    }

    // ------------------------------------------------------------------
    //  SandboxLockStrategy — PostgreSQL native advisory locks
    // ------------------------------------------------------------------

    @Override
    public SandboxLease tryEnter(String lockName, int timeoutSeconds) throws InterruptedException {
        Objects.requireNonNull(lockName, "lockName");
        if (timeoutSeconds < 0) {
            throw new IllegalArgumentException("timeoutSeconds must be non-negative");
        }
        long lockKey = composeLockKey(lockName);
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        LOG.debug("[postgres-lock] Acquiring: {} -> {}", lockName, lockKey);

        try {
            Connection conn = getDataSource().getConnection();
            try {
                while (true) {
                    try (PreparedStatement ps =
                            conn.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                        ps.setLong(1, lockKey);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next() && rs.getBoolean(1)) {
                                LOG.debug("[postgres-lock] Acquired: {}", lockKey);
                                return PostgresLease.acquire(conn, lockKey);
                            }
                        }
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        throw new InterruptedException(
                                "Timed out waiting for PostgreSQL advisory lock: "
                                        + lockName
                                        + " (timeout="
                                        + timeoutSeconds
                                        + "s)");
                    }
                    TimeUnit.MILLISECONDS.sleep(100);
                }
            } catch (InterruptedException e) {
                closeConnection(conn);
                throw e;
            } catch (SQLException e) {
                closeConnection(conn);
                throw new RuntimeException(
                        "Failed to acquire PostgreSQL advisory lock: " + lockName, e);
            }
        } catch (SQLException e) {
            throw new RuntimeException(
                    "Failed to acquire PostgreSQL advisory lock: " + lockName, e);
        }
    }

    /**
     * Maps a lock name to a 64-bit advisory-lock key by folding the first 8 bytes of its SHA-256
     * digest. Distinct names collide with probability ~2^-32, matching the legacy PostgreSQL
     * module's MurmurHash3 width.
     */
    private static long composeLockKey(String lockName) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(lockName.getBytes(StandardCharsets.UTF_8));
            long key = 0L;
            for (int i = 0; i < Long.BYTES; i++) {
                key = (key << 8) | (digest[i] & 0xFFL);
            }
            return key;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * Lease backed by {@code pg_advisory_unlock} plus connection close. Closing the connection also
     * releases the advisory lock automatically as a safety net.
     */
    private static final class PostgresLease implements SandboxLease {

        private final Connection conn;
        private final long lockKey;

        // Keep the optional Harness lease implementation out of dialect class verification.
        static SandboxLease acquire(Connection conn, long lockKey) {
            return new PostgresLease(conn, lockKey);
        }

        PostgresLease(Connection conn, long lockKey) {
            this.conn = conn;
            this.lockKey = lockKey;
        }

        @Override
        public void close() {
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                ps.setLong(1, lockKey);
                ps.executeQuery();
                LOG.debug("[postgres-lock] Released: {}", lockKey);
            } catch (Exception e) {
                LOG.warn(
                        "[postgres-lock] Failed to release PostgreSQL advisory lock {}: {}",
                        lockKey,
                        e.getMessage(),
                        e);
            } finally {
                closeConnection(conn);
            }
        }
    }

    // ------------------------------------------------------------------
    //  Detection
    // ------------------------------------------------------------------

    @Override
    public boolean supports(DatabaseMetaData metaData) throws SQLException {
        return metaData.getDatabaseProductName().toLowerCase(Locale.ROOT).contains("postgresql");
    }

    @Override
    public String durableName() {
        return "postgresql";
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

    private static final String POSTGRES_TIME =
            "CAST(EXTRACT(EPOCH FROM clock_timestamp())*1000 AS BIGINT)";
    private static final String POSTGRES_FLUSH =
            """
            WITH roots AS (
                    SELECT * FROM unnest(?::text[],?::text[]) AS r(record_key,payload)),
                parts AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[])
                    AS p(record_key,part_key,payload)),
                work AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[],?::bigint[],?::text[])
                    AS w(record_key,queue,work_id,ready_at,payload)),
                put_parts AS (
                    INSERT INTO durable_parts(record_key,part_key,payload)
                    SELECT p.record_key,p.part_key,p.payload FROM parts p WHERE p.payload IS NOT NULL
                    ON CONFLICT(record_key,part_key) DO UPDATE SET payload=excluded.payload),
                delete_parts AS (
                    DELETE FROM durable_parts d USING parts p
                    WHERE d.record_key=p.record_key AND d.part_key=p.part_key AND p.payload IS NULL),
                put_work AS (
                    INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload)
                    SELECT w.queue,w.record_key,w.work_id,w.ready_at,w.payload FROM work w
                    WHERE w.ready_at>=0
                    ON CONFLICT(queue,record_key,work_id) DO UPDATE
                    SET ready_at=excluded.ready_at,payload=excluded.payload
                    WHERE durable_work.ready_at<>excluded.ready_at
                        OR durable_work.payload<>excluded.payload),
                delete_work AS (
                    DELETE FROM durable_work d USING work w
                    WHERE d.record_key=w.record_key AND d.queue=w.queue AND d.work_id=w.work_id
                        AND w.ready_at<0)
            UPDATE durable_records d SET payload=r.payload FROM roots r
            WHERE d.record_key=r.record_key AND d.payload IS DISTINCT FROM r.payload
            """;

    private static final String POSTGRES_CREATE_SCOPES =
            """
            WITH seeds AS (
                SELECT * FROM unnest(?::text[],?::text[]) AS s(record_key,payload)),
                created AS (
                    INSERT INTO durable_records(record_key,payload)
                    SELECT record_key,payload FROM seeds ORDER BY record_key
                    ON CONFLICT(record_key) DO UPDATE SET payload=excluded.payload
                    WHERE durable_records.payload IS NULL RETURNING record_key),
                parts AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[])
                    AS p(record_key,part_key,payload)),
                work AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[],?::bigint[],?::text[])
                    AS w(record_key,queue,work_id,ready_at,payload)),
                put_parts AS (
                    INSERT INTO durable_parts(record_key,part_key,payload)
                    SELECT p.record_key,p.part_key,p.payload FROM parts p JOIN created USING(record_key)
                    ON CONFLICT(record_key,part_key) DO UPDATE SET payload=excluded.payload),
                put_work AS (
                    INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload)
                    SELECT w.queue,w.record_key,w.work_id,w.ready_at,w.payload
                    FROM work w JOIN created USING(record_key)
                    ON CONFLICT(queue,record_key,work_id) DO UPDATE
                    SET ready_at=excluded.ready_at,payload=excluded.payload)
            SELECT record_key FROM created
            """;

    @Override
    public String durableClock() {
        return POSTGRES_TIME;
    }

    @Override
    public boolean durablePush() {
        return true;
    }

    @Override
    public boolean durableLockFirst() {
        return true;
    }

    @Override
    public boolean durableLockReturnsClock() {
        return true;
    }

    @Override
    public String durableOrderedKey(String column) {
        return column + " COLLATE \"C\"";
    }

    @Override
    public String durableLockSql() {
        return "WITH locked AS (SELECT payload FROM durable_records WHERE record_key=? FOR UPDATE)"
                + " SELECT payload, "
                + POSTGRES_TIME
                + " FROM locked";
    }

    @Override
    public java.util.Map<String, java.util.List<String>> durableTableDdls() {
        var tables = super.durableTableDdls();
        tables.forEach(
                (name, ddls) -> {
                    if (name.equals("durable_records"))
                        tables.put(
                                name,
                                java.util.List.of(
                                        ddls.get(0),
                                        "CREATE INDEX IF NOT EXISTS durable_records_key_order ON"
                                                + " durable_records(record_key COLLATE \"C\") WHERE"
                                                + " payload IS NOT NULL"));
                    if (name.equals("durable_parts"))
                        tables.put(
                                name,
                                java.util.List.of(
                                        ddls.get(0),
                                        "CREATE INDEX IF NOT EXISTS durable_parts_key_order ON"
                                            + " durable_parts(record_key,part_key COLLATE \"C\")"));
                });
        return tables;
    }

    @Override
    public void prepareDurableTransaction(Connection c, boolean writable) throws SQLException {
        if (!writable) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setReadOnly(true);
        }
    }

    @Override
    public void beginDurableWrite(Connection connection, long idleMillis) throws SQLException {
        // Use the shorter of the database limit and the leases served by this host.
        try (var statement =
                connection.prepareStatement(
                        "SELECT set_config('idle_in_transaction_session_timeout', ? ,true) WHERE"
                            + " current_setting('idle_in_transaction_session_timeout')::interval ="
                            + " interval '0' OR"
                            + " current_setting('idle_in_transaction_session_timeout')::interval >"
                            + " ?::interval")) {
            String timeout = idleMillis + "ms";
            statement.setString(1, timeout);
            statement.setString(2, timeout);
            statement.execute();
        }
    }

    private static final DurableBatch BATCH =
            new DurableBatch(
                    POSTGRES_FLUSH,
                    POSTGRES_CREATE_SCOPES,
                    "SELECT record_key,payload FROM durable_records WHERE"
                            + " record_key=ANY(?::text[])",
                    "SELECT w.record_key,w.work_id,w.ready_at,w.payload,r.payload,"
                            + POSTGRES_TIME
                            + " FROM durable_work w JOIN durable_records r"
                            + " USING(record_key) WHERE w.queue=? AND w.ready_at<=(SELECT "
                            + POSTGRES_TIME
                            + ") ORDER BY w.ready_at,w.record_key,w.work_id LIMIT ? FOR"
                            + " UPDATE OF r SKIP LOCKED",
                    "SELECT p.record_key,p.part_key,p.payload FROM unnest(?::text[],?::text[])"
                            + " AS requested(record_key,part_key) JOIN durable_parts p"
                            + " USING(record_key,part_key)",
                    "WITH locked AS MATERIALIZED (SELECT record_key,payload FROM"
                            + " durable_records WHERE record_key=ANY(?::text[]) ORDER"
                            + " BY record_key FOR UPDATE) SELECT record_key,payload,"
                            + POSTGRES_TIME
                            + " FROM locked");

    @Override
    public DurableBatch durableBatch() {
        return BATCH;
    }
}
