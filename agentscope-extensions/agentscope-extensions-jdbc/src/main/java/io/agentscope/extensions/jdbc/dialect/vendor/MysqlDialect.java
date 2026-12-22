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
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MySQL / MariaDB dialect.
 *
 * <p>Overrides DDL ({@code LONGTEXT}, {@code ENGINE=InnoDB}, {@code utf8mb4}), UPSERT
 * syntax ({@code ON DUPLICATE KEY UPDATE}), table-existence check ({@code DATABASE()}),
 * and lock acquisition ({@code GET_LOCK} / {@code RELEASE_LOCK}). All other business SQL
 * inherits ANSI defaults.
 *
 * @author shanhongyu
 */
public class MysqlDialect extends AbstractJdbcDialect {

    private static final Logger log = LoggerFactory.getLogger(MysqlDialect.class);

    /** MySQL {@code GET_LOCK} name limit (characters, ASCII lock names are 1 byte each). */
    private static final int MAX_LOCK_NAME_LENGTH = 64;

    /**
     * Hex chars of the SHA-256 digest embedded in a normalized lock name — 32 hex chars = 128
     * bits, matching the reviewer-recommended collision strength.
     */
    private static final int LOCK_NAME_HASH_HEX_LENGTH = 32;

    private static final String SHA_256 = "SHA-256";

    // ------------------------------------------------------------------
    //  StoreDialect
    // ------------------------------------------------------------------

    @Override
    public BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        return new BoundSql(
                "SELECT "
                        + utf8Projection("item_key")
                        + " FROM "
                        + storeTableName()
                        + " WHERE namespace_path = "
                        + utf8Text("?")
                        + " AND item_key LIKE "
                        + utf8Text("?")
                        + " COLLATE utf8mb4_bin ESCAPE '"
                        + storeLikeEscapeChar()
                        + "'"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                utf8Bytes(namespacePath),
                utf8Bytes(likePattern(keyPrefix)),
                limit,
                offset);
    }

    @Override
    public String storeListedKey(ResultSet row) throws SQLException {
        return readUtf8(row, 1);
    }

    @Override
    public String storeBatchSql(String requests) {
        return "SELECT requested.request_index, "
                + utf8Projection("item.value_json")
                + ", item.version FROM "
                + storeTableName()
                + " AS item JOIN ("
                + requests
                + ") AS requested ON item.item_key = "
                + utf8ComparisonValue("requested.item_key")
                + " WHERE item.namespace_path = "
                + utf8ComparisonValue("?");
    }

    @Override
    public Object storeBatchParameter(String value) {
        return utf8Bytes(value);
    }

    @Override
    public String storeBatchResultJson(ResultSet row) throws SQLException {
        return readUtf8(row, 2);
    }

    private static byte[] utf8Bytes(String value) {
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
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
    public List<String> storeCreateTableDdls() {
        // Keep composite PK under InnoDB utf8mb4 3072-byte limit:
        // (512 + 255) * 4 = 3068 bytes. idx_namespace (512 * 4 = 2048 bytes) also fits.
        // The key columns pin a binary collation: utf8mb4's default collation is
        // case-insensitive (utf8mb4_0900_ai_ci on MySQL 8.0+, utf8mb4_general_ci on 5.7
        // and MariaDB), which makes "README.md" and "readme.md" collide on the primary
        // key so that the second put silently overwrites the first. Payload columns keep
        // the table default.
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + storeTableName()
                        + " ("
                        + "  namespace_path VARCHAR(512)  COLLATE utf8mb4_bin NOT NULL,"
                        + "  item_key       VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL,"
                        + "  value_json     LONGTEXT      NOT NULL,"
                        + "  version        BIGINT        NOT NULL,"
                        + "  updated_at     BIGINT        NOT NULL,"
                        + "  PRIMARY KEY (namespace_path, item_key),"
                        + "  INDEX idx_namespace (namespace_path)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    @Override
    public BoundSql storeUpsert(String namespacePath, String key, String json, long timestamp) {
        return new BoundSql(
                "INSERT INTO "
                        + storeTableName()
                        + " (namespace_path, item_key, value_json, version, updated_at)"
                        + " VALUES (?, ?, ?, 1, ?)"
                        + " ON DUPLICATE KEY UPDATE"
                        + "   value_json = VALUES(value_json),"
                        + "   version    = version + 1,"
                        + "   updated_at = VALUES(updated_at)",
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
        // Same reasoning as storeCreateTableDdls(): session ids and state keys are exact
        // identifiers and must not collide under case-insensitive comparison.
        return List.of(
                """
                CREATE TABLE IF NOT EXISTS %s (
                  session_id  VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
                  state_key   VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
                  item_index  INT          NOT NULL DEFAULT 0,
                  state_data  LONGTEXT     NOT NULL,
                  version     BIGINT       NOT NULL DEFAULT 0,
                  created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
                  updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  PRIMARY KEY (session_id, state_key, item_index),
                  INDEX idx_session (session_id)
                ) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci\
                """
                        .formatted(sessionStateTableName()));
    }

    @Override
    public BoundSql sessionStateUpsert(
            String sessionId, String stateKey, int itemIndex, String stateData) {
        return new BoundSql(
                "INSERT INTO "
                        + sessionStateTableName()
                        + " (session_id, state_key, item_index, state_data, version)"
                        + " VALUES (?, ?, ?, ?, 1)"
                        + " ON DUPLICATE KEY UPDATE state_data = VALUES(state_data),"
                        + "   version = version + 1",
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
        // snapshot_id is the primary key and a caller-supplied identifier, so it pins the same
        // binary collation as the other key columns: the table default is case-insensitive, and
        // two snapshot ids differing only in letter case would otherwise share a row. The table
        // states its charset and engine explicitly, like the store table.
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + snapshotTableName()
                        + " ("
                        + "  snapshot_id VARCHAR(512) COLLATE utf8mb4_bin NOT NULL PRIMARY KEY, "
                        + "  data LONGBLOB NOT NULL, "
                        + "  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    @Override
    public BoundSql snapshotUpsert(String snapshotId, InputStream data) {
        return new BoundSql(
                "INSERT INTO "
                        + snapshotTableName()
                        + " (snapshot_id, data) VALUES (?, ?)"
                        + " ON DUPLICATE KEY UPDATE"
                        + "   data = VALUES(data),"
                        + "   created_at = CURRENT_TIMESTAMP",
                snapshotId,
                data);
    }

    // ------------------------------------------------------------------
    //  SkillDialect / SkillResourcesDialect
    // ------------------------------------------------------------------

    /**
     * Skill tables ported verbatim from the deprecated skill-mysql-repository module:
     * auto-increment id, per-namespace unique names through the inlined
     * {@code UNIQUE KEY uk_namespace_name (namespace, name)}, utf8mb4 with unicode
     * collation, on-update timestamp, and the resources' composite PK plus cascading FK.
     * The {@code namespace} columns are pinned to {@code utf8mb4_bin}: the namespace is
     * the isolation boundary and must not fold case under the table's case-insensitive
     * default — the same rationale as the store/session key columns — while {@code name}
     * keeps that default, preserving the legacy lookup behavior. Only the table names are
     * resolved through the dialect instead of a hard-coded {@code database.table} prefix —
     * tables now live in the connection's current database, like the base tables.
     */
    @Override
    public List<String> skillCreateTableDdls() {
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillTableName()
                        + " ("
                        + "  id            BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,"
                        + "  namespace     VARCHAR(64) COLLATE utf8mb4_bin NOT NULL"
                        + " DEFAULT 'default',"
                        + "  name          VARCHAR(255) NOT NULL,"
                        + "  description   TEXT NOT NULL,"
                        + "  skill_content LONGTEXT NOT NULL,"
                        + "  source        VARCHAR(255) NOT NULL,"
                        + "  metadata_json LONGTEXT NULL,"
                        + "  created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + "    ON UPDATE CURRENT_TIMESTAMP,"
                        + "  UNIQUE KEY uk_namespace_name (namespace, name)"
                        + ") DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    @Override
    public List<String> skillResourcesCreateTableDdls() {
        // idx_namespace mirrors the store table's: the bulk resource statements filter by
        // namespace on a table shared by every namespace, and PRIMARY KEY (id,
        // resource_path) cannot serve that predicate (namespace is not a prefix).
        return List.of(
                "CREATE TABLE IF NOT EXISTS "
                        + skillResourcesTableName()
                        + " ("
                        + "  id               BIGINT NOT NULL,"
                        + "  namespace        VARCHAR(64) COLLATE utf8mb4_bin NOT NULL"
                        + " DEFAULT 'default',"
                        + "  resource_path    VARCHAR(500) NOT NULL,"
                        + "  resource_content LONGTEXT NOT NULL,"
                        + "  created_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                        + "  updated_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + "    ON UPDATE CURRENT_TIMESTAMP,"
                        + "  PRIMARY KEY (id, resource_path),"
                        + "  INDEX idx_namespace (namespace),"
                        + "  FOREIGN KEY (id) REFERENCES "
                        + skillTableName()
                        + "(id) ON DELETE CASCADE"
                        + ") DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    // ------------------------------------------------------------------
    //  SandboxLockStrategy — MySQL native GET_LOCK
    // ------------------------------------------------------------------

    @Override
    public SandboxLease tryEnter(String lockName, int timeoutSeconds) throws InterruptedException {
        String normalized = normalizeLockName(lockName);
        log.debug("[mysql-lock] Acquiring: {}", normalized);

        try {
            Connection conn = getDataSource().getConnection();
            try (PreparedStatement ps = conn.prepareStatement("SELECT GET_LOCK(?, ?)")) {
                ps.setString(1, normalized);
                ps.setInt(2, timeoutSeconds);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 1) {
                        log.debug("[mysql-lock] Acquired: {}", normalized);
                        return MysqlLease.acquire(conn, normalized);
                    }
                }
            } catch (Exception e) {
                closeConnection(conn);
                throw e;
            }
            closeConnection(conn);
            throw new InterruptedException(
                    "Timed out waiting for MySQL lock: "
                            + normalized
                            + " (timeout="
                            + timeoutSeconds
                            + "s)");
        } catch (InterruptedException e) {
            throw e;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to acquire MySQL lock: " + normalized, e);
        }
    }

    private static String normalizeLockName(String lockName) {
        if (lockName.length() <= MAX_LOCK_NAME_LENGTH) {
            return lockName;
        }
        // Truncate the prefix and append a SHA-256 digest so that two distinct long lock
        // names can never map to the same normalized name (String.hashCode is only 32 bits
        // and collides under high cardinality — a collision would let one agent's
        // RELEASE_LOCK release another agent's lock).
        String hash = sha256Hex(lockName);
        int prefixLength = MAX_LOCK_NAME_LENGTH - 1 - LOCK_NAME_HASH_HEX_LENGTH;
        return lockName.substring(0, prefixLength)
                + ":"
                + hash.substring(0, LOCK_NAME_HASH_HEX_LENGTH);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance(SHA_256);
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /** Lease backed by MySQL {@code RELEASE_LOCK()} and connection close. */
    private static final class MysqlLease implements SandboxLease {

        private final Connection conn;
        private final String lockName;

        // Keep the optional Harness lease implementation out of dialect class verification.
        static SandboxLease acquire(Connection conn, String lockName) {
            return new MysqlLease(conn, lockName);
        }

        MysqlLease(Connection conn, String lockName) {
            this.conn = conn;
            this.lockName = lockName;
        }

        @Override
        public void close() {
            try (PreparedStatement ps = conn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                ps.setString(1, lockName);
                ps.executeQuery();
                log.debug("[mysql-lock] Released: {}", lockName);
            } catch (Exception e) {
                log.warn("[mysql-lock] Failed to release {}: {}", lockName, e.getMessage(), e);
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
        String name = metaData.getDatabaseProductName().toLowerCase(Locale.ROOT);
        return name.contains("mysql") || name.contains("mariadb");
    }

    @Override
    public String durableName() {
        return "mysql";
    }

    @Override
    public String durableClock() {
        return "CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED)";
    }

    @Override
    public String durableInsertSql() {
        return "INSERT INTO durable_records(record_key) VALUES (?) ON DUPLICATE KEY UPDATE"
                + " record_key=record_key";
    }

    @Override
    public String durablePartSql() {
        return "INSERT INTO durable_parts(record_key,part_key,payload) VALUES (?,?,?) ON DUPLICATE"
                + " KEY UPDATE payload=VALUES(payload)";
    }

    @Override
    public String durableWorkSql() {
        return "INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload) VALUES"
                + " (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                + " ready_at=VALUES(ready_at),payload=VALUES(payload)";
    }

    @Override
    public java.util.Map<String, java.util.List<String>> durableTableDdls() {
        // 512 UTF-16 code units need at most 1536 UTF-8 bytes. The three work keys together
        // exceed InnoDB's 3072-byte index limit, so index a digest of the full framed identity.
        return java.util.Map.of(
                "durable_records",
                        java.util.List.of(
                                "CREATE TABLE IF NOT EXISTS durable_records (record_key"
                                        + " VARBINARY(1536) PRIMARY KEY, payload LONGTEXT)"
                                        + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"),
                "durable_parts",
                        java.util.List.of(
                                "CREATE TABLE IF NOT EXISTS durable_parts (record_key"
                                    + " VARBINARY(1536) NOT NULL, part_key VARBINARY(1536) NOT"
                                    + " NULL, payload LONGTEXT NOT NULL, PRIMARY"
                                    + " KEY(record_key,part_key)) ENGINE=InnoDB ROW_FORMAT=DYNAMIC"
                                    + " DEFAULT CHARSET=utf8mb4"),
                "durable_work",
                        java.util.List.of(
                                "CREATE TABLE IF NOT EXISTS durable_work (queue VARBINARY(768) NOT"
                                    + " NULL, record_key VARBINARY(1536) NOT NULL, work_id"
                                    + " VARBINARY(1536) NOT NULL, ready_at BIGINT NOT NULL, payload"
                                    + " LONGTEXT NOT NULL, identity_key BINARY(32) GENERATED ALWAYS"
                                    + " AS (UNHEX(SHA2(CONCAT_WS(':',HEX(queue),HEX(record_key),HEX(work_id)),256)))"
                                    + " STORED, UNIQUE KEY durable_work_identity(identity_key),"
                                    + " INDEX durable_work_ready(queue,ready_at), INDEX"
                                    + " durable_work_scoped_ready(queue,record_key,ready_at))"
                                    + " ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4"));
    }
}
