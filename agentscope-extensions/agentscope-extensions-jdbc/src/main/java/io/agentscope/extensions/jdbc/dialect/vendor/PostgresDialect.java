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
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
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
    public boolean storeRequiresPointReadsForBatch(DataSource dataSource) {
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
            query.setString(1, storeTableName());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException(
                            "Store table or key column does not exist: " + storeTableName());
                }
                return rows.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read key type for " + storeTableName(), e);
        }
    }

    private static final String PREFIX_KEY = "item_key::text COLLATE pg_catalog.\"C\"";

    /**
     * Lists keys under a prefix without a connection. Uses the key range when the prefix has an
     * ASCII successor; otherwise falls back to {@code LIKE} because a non-ASCII upper bound may
     * not exist or may not be representable in the server encoding. The connection-aware overload
     * can use the range for Unicode prefixes when both server and client encodings are UTF-8.
     */
    @Override
    public BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        String prefix = keyPrefix == null ? "" : keyPrefix;
        String upper = KeyPrefixes.upperBound(prefix);
        return listKeysSql(
                namespacePath, prefix, hasAsciiSuccessor(prefix) ? upper : null, limit, offset);
    }

    /**
     * Lists keys under a prefix, probing the connection's server and client encodings before
     * using the key range for Unicode prefixes. The range predicate compares text in {@code "C"}
     * order, while pagination keeps the key column's original collation.
     */
    @Override
    public BoundSql storeListKeys(
            Connection connection, String namespacePath, String keyPrefix, int limit, int offset)
            throws SQLException {
        String prefix = keyPrefix == null ? "" : keyPrefix;
        String upper = KeyPrefixes.upperBound(prefix);
        // Unicode ranges need a UTF-8 server and a client that can send the upper bound losslessly.
        if (upper != null && !hasAsciiSuccessor(prefix)) {
            try (var statement = connection.createStatement();
                    var row =
                            statement.executeQuery(
                                    "SELECT current_setting('server_encoding') = 'UTF8'"
                                            + " AND current_setting('client_encoding') = 'UTF8'")) {
                if (!row.next() || !row.getBoolean(1)) {
                    upper = null;
                }
            }
        }
        return listKeysSql(namespacePath, prefix, upper, limit, offset);
    }

    private static boolean hasAsciiSuccessor(String prefix) {
        return !prefix.isEmpty() && prefix.charAt(prefix.length() - 1) < 0x7f;
    }

    private BoundSql listKeysSql(
            String namespace, String prefix, String upper, int limit, int offset) {
        String select = "SELECT item_key FROM " + storeTableName() + " WHERE namespace_path = ?";
        String page = " ORDER BY item_key LIMIT ? OFFSET ?";
        if (prefix.isEmpty()) {
            return new BoundSql(select + page, namespace, limit, offset);
        }
        if (upper != null) {
            // The range compares keys bytewise; pagination keeps the key column's collation.
            return new BoundSql(
                    select + " AND " + PREFIX_KEY + " >= ? AND " + PREFIX_KEY + " < ?" + page,
                    namespace,
                    prefix,
                    upper,
                    limit,
                    offset);
        }
        return new BoundSql(
                select
                        + " AND "
                        + PREFIX_KEY
                        + " LIKE ? ESCAPE '"
                        + storeLikeEscapeChar()
                        + "'"
                        + page,
                namespace,
                likePattern(prefix),
                limit,
                offset);
    }

    @Override
    public List<String> storeCreateTableDdls() {
        return standardStoreDdls();
    }

    private List<String> standardStoreDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS " + storeTableName() + STORE_COLUMNS,
                namespaceIndexDdl(storeTableName(), storeTableName()));
    }

    private static String namespaceIndexDdl(String tableName, String tableTarget) {
        return "CREATE INDEX IF NOT EXISTS "
                + tableName
                + "_namespace_idx ON "
                + tableTarget
                + " (namespace_path)";
    }

    private static final String STORE_COLUMNS =
            " ("
                    + "  namespace_path VARCHAR(2048) NOT NULL,"
                    + "  item_key       VARCHAR(2048) NOT NULL,"
                    + "  value_json     TEXT          NOT NULL,"
                    + "  version        BIGINT        NOT NULL,"
                    + "  updated_at     BIGINT        NOT NULL,"
                    + "  PRIMARY KEY (namespace_path, item_key)"
                    + ")";

    @Override
    protected void executeTableDdls(Statement statement, String tableName, List<String> ddls)
            throws SQLException {
        if (!tableName.equals(storeTableName()) || !ddls.equals(standardStoreDdls())) {
            super.executeTableDdls(statement, tableName, ddls);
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
                statement.execute(namespaceIndexDdl(tableName, table.name()));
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
    public int durableIsolation(boolean writable) {
        return Connection.TRANSACTION_NONE;
    }

    @Override
    public void beginDurableSnapshot(Connection c) throws SQLException {
        try (var statement = c.createStatement()) {
            statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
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
