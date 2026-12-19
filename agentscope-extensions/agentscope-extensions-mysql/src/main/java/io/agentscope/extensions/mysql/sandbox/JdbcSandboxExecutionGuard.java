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
package io.agentscope.extensions.mysql.sandbox;

import io.agentscope.harness.agent.sandbox.SandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Objects;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDBC-backed {@link SandboxExecutionGuard} using MySQL {@code GET_LOCK()} / {@code RELEASE_LOCK()},
 * falling back to a portable table-based lock when the native call fails (issue #111:
 * OceanBase MySQL mode does not provide {@code GET_LOCK()}).
 *
 * <p>Each lock is identified by a string key derived from the {@link SandboxIsolationKey}'s scope
 * and value. {@code GET_LOCK()} blocks until the lock is available or the timeout expires.
 * The lock is tied to the database connection — when the connection closes, the lock is
 * automatically released.
 *
 * <p><b>Fallback (issue #111):</b> when {@code GET_LOCK()} fails with a {@link SQLException}
 * (e.g. "function does not exist" on OceanBase), acquisition retries against a dedicated
 * lock table: purge of expired rows + {@code INSERT} with primary-key contention and
 * exponential backoff. Waiting for the lock until timeout does <em>not</em> fall back — a
 * table lock would contend with the same holder anyway. Fallback lock rows carry an
 * {@code expires_at} TTL (builder-configurable, default 10 minutes) so a crashed holder's
 * orphaned row cannot deadlock the key forever; the next acquirer purges expired rows
 * first. Rows also carry a per-acquisition owner token: {@code close()} deletes only its
 * own row, so a holder that overran its TTL cannot delete a successor's row.
 *
 * <p>The fallback table is named {@code agentscope_sandbox_locks} — deliberately distinct
 * from {@code AbstractJdbcDialect}'s {@code agentscope_distributed_locks}, whose schema
 * (no {@code owner} column) would break this guard's inserts if both modules ever shared
 * one database.
 *
 * <p>The returned {@link SandboxLease#close()} releases the lock (own table row delete, or
 * {@code RELEASE_LOCK()} plus connection close for the native path), ensuring the lock is
 * freed even if the caller forgets to release it.
 *
 * <p><b>Important:</b> MySQL named locks are server-scoped, not database-scoped. Use a unique
 * {@code keyPrefix} to avoid collisions with other applications sharing the same MySQL server.
 */
public final class JdbcSandboxExecutionGuard implements SandboxExecutionGuard {

    private static final Logger log = LoggerFactory.getLogger(JdbcSandboxExecutionGuard.class);

    private static final String DEFAULT_KEY_PREFIX = "agentscope:sandbox:lock:";

    /**
     * Lock table backing the GET_LOCK-unavailable fallback (issue #111). Named distinctly
     * from {@code AbstractJdbcDialect}'s {@code agentscope_distributed_locks}: that table
     * has no {@code owner} column, and both modules could plausibly share one database.
     */
    private static final String LOCK_TABLE = "agentscope_sandbox_locks";

    /** Default TTL of a fallback table-lock row; bounds a crashed holder's orphaned row. */
    private static final Duration DEFAULT_TABLE_LOCK_TTL = Duration.ofMinutes(10);

    private static final int INITIAL_BACKOFF_MS = 50;
    private static final int MAX_BACKOFF_MS = 1000;

    private final DataSource dataSource;
    private final String keyPrefix;
    private final int lockTimeoutSeconds;
    private final Duration tableLockTtl;

    /** Whether the fallback lock table has been created; DDL runs once per instance. */
    private volatile boolean lockTableEnsured;

    private JdbcSandboxExecutionGuard(Builder builder) {
        this.dataSource = builder.dataSource;
        this.keyPrefix = builder.keyPrefix;
        this.lockTimeoutSeconds = builder.lockTimeoutSeconds;
        this.tableLockTtl = builder.tableLockTtl;
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    @Override
    public SandboxLease tryEnter(SandboxIsolationKey key) throws InterruptedException {
        String lockName = composeLockName(key);
        log.debug("[sandbox-guard] Acquiring MySQL lock: {}", lockName);

        try {
            Connection conn = dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement("SELECT GET_LOCK(?, ?)")) {
                ps.setString(1, lockName);
                ps.setInt(2, lockTimeoutSeconds);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 1) {
                        log.debug("[sandbox-guard] Acquired MySQL lock: {}", lockName);
                        return new MysqlLease(conn, lockName);
                    }
                }
            } catch (Exception e) {
                conn.close();
                throw e;
            }
            conn.close();
            throw new InterruptedException(
                    "Timed out waiting for MySQL lock: "
                            + lockName
                            + " (timeout="
                            + lockTimeoutSeconds
                            + "s)");
        } catch (InterruptedException e) {
            throw e;
        } catch (SQLException e) {
            // Issue #111: GET_LOCK() unavailable (e.g. OceanBase MySQL mode rejects the
            // function) — fall back to the portable table lock instead of failing the
            // sandbox acquisition. A lock-wait timeout above is an InterruptedException
            // and never reaches here.
            log.warn(
                    "[sandbox-guard] GET_LOCK unavailable for {}, falling back to table lock"
                            + " ({})",
                    lockName,
                    e.getMessage());
            return acquireTableLock(lockName);
        }
    }

    // ------------------------------------------------------------------
    //  Table-based fallback (issue #111)
    // ------------------------------------------------------------------

    /**
     * Acquires the named lock via the fallback lock table: purge this key's expired row,
     * then {@code INSERT} — primary-key contention means only one holder wins; losers back
     * off exponentially and retry until the lock timeout expires. Each acquisition stamps a
     * fresh owner token so its {@link TableLease} can never delete a successor's row.
     */
    private SandboxLease acquireTableLock(String lockName) throws InterruptedException {
        ensureLockTable();
        String owner = java.util.UUID.randomUUID().toString();
        String purgeSql = "DELETE FROM " + LOCK_TABLE + " WHERE lock_name = ? AND expires_at < ?";
        String insertSql =
                "INSERT INTO " + LOCK_TABLE + " (lock_name, expires_at, owner) VALUES (?, ?, ?)";
        long deadline = System.currentTimeMillis() + lockTimeoutSeconds * 1000L;
        int backoff = INITIAL_BACKOFF_MS;

        while (true) {
            try (Connection conn = dataSource.getConnection()) {
                long now = System.currentTimeMillis();
                try (PreparedStatement purge = conn.prepareStatement(purgeSql)) {
                    purge.setString(1, lockName);
                    purge.setLong(2, now);
                    purge.executeUpdate();
                }
                try (PreparedStatement insert = conn.prepareStatement(insertSql)) {
                    insert.setString(1, lockName);
                    insert.setLong(2, now + tableLockTtl.toMillis());
                    insert.setString(3, owner);
                    insert.executeUpdate();
                    log.debug("[sandbox-guard] Acquired table lock: {}", lockName);
                    return new TableLease(dataSource, lockName, owner);
                }
            } catch (SQLException e) {
                if (!isDuplicateKey(e)) {
                    throw new RuntimeException("Failed to acquire table lock: " + lockName, e);
                }
                if (System.currentTimeMillis() >= deadline) {
                    throw new InterruptedException(
                            "Timed out waiting for table lock: "
                                    + lockName
                                    + " (timeout="
                                    + lockTimeoutSeconds
                                    + "s)");
                }
                Thread.sleep(backoff);
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            }
        }
    }

    private void ensureLockTable() {
        if (lockTableEnsured) {
            return;
        }
        // Expiry is epoch millis: portable across MySQL/OceanBase/H2, no timezone
        // round-tripping, no TIMESTAMP 2038 ceiling.
        String ddl =
                "CREATE TABLE IF NOT EXISTS "
                        + LOCK_TABLE
                        + " (lock_name VARCHAR(255) NOT NULL PRIMARY KEY,"
                        + " expires_at BIGINT NOT NULL,"
                        + " owner VARCHAR(64) NOT NULL)";
        try (Connection conn = dataSource.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute(ddl);
            lockTableEnsured = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize lock table: " + LOCK_TABLE, e);
        }
    }

    /**
     * Primary-key violation detection for the INSERT-contention loop: SQLSTATE 23xxx covers
     * MySQL ({@code 23000}, error 1062) and H2 alike.
     */
    private static boolean isDuplicateKey(SQLException e) {
        if (e instanceof java.sql.SQLIntegrityConstraintViolationException) {
            return true;
        }
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    private String composeLockName(SandboxIsolationKey key) {
        String raw = keyPrefix + key.getScope().name().toLowerCase() + ":" + key.getValue();
        if (raw.length() <= 64) {
            return raw;
        }
        // MySQL GET_LOCK() supports max 64 characters; hash if longer
        int hash = raw.hashCode();
        return raw.substring(0, 50) + ":" + Integer.toHexString(hash);
    }

    private static final class MysqlLease implements SandboxLease {

        private final Connection conn;
        private final String lockName;

        MysqlLease(Connection conn, String lockName) {
            this.conn = conn;
            this.lockName = lockName;
        }

        @Override
        public void close() {
            try {
                try (PreparedStatement ps = conn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    ps.setString(1, lockName);
                    ps.executeQuery();
                    log.debug("[sandbox-guard] Released MySQL lock: {}", lockName);
                }
            } catch (Exception e) {
                log.warn(
                        "[sandbox-guard] Failed to release MySQL lock {}: {}",
                        lockName,
                        e.getMessage(),
                        e);
            } finally {
                try {
                    conn.close();
                } catch (SQLException e) {
                    log.warn("[sandbox-guard] Failed to close lock connection: {}", e.getMessage());
                }
            }
        }
    }

    /**
     * Lease backed by a DELETE of this acquisition's own fallback lock-table row. The owner
     * token in the WHERE clause matters: if this holder overran its TTL, its row was purged
     * and re-inserted by a successor — a bare {@code DELETE ... WHERE lock_name = ?} would
     * delete the successor's row and let a third acquirer in.
     */
    private static final class TableLease implements SandboxLease {

        private final DataSource dataSource;
        private final String lockName;
        private final String owner;

        TableLease(DataSource dataSource, String lockName, String owner) {
            this.dataSource = dataSource;
            this.lockName = lockName;
            this.owner = owner;
        }

        @Override
        public void close() {
            String deleteSql = "DELETE FROM " + LOCK_TABLE + " WHERE lock_name = ? AND owner = ?";
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, lockName);
                ps.setString(2, owner);
                ps.executeUpdate();
                log.debug("[sandbox-guard] Released table lock: {}", lockName);
            } catch (SQLException e) {
                log.warn(
                        "[sandbox-guard] Failed to release table lock {}: {}",
                        lockName,
                        e.getMessage());
            }
        }
    }

    public static final class Builder {

        private static final int DEFAULT_LOCK_TIMEOUT_SECONDS = 1800; // 30 minutes

        private final DataSource dataSource;
        private String keyPrefix = DEFAULT_KEY_PREFIX;
        private int lockTimeoutSeconds = DEFAULT_LOCK_TIMEOUT_SECONDS;
        private Duration tableLockTtl = DEFAULT_TABLE_LOCK_TTL;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder keyPrefix(String keyPrefix) {
            if (keyPrefix == null || keyPrefix.isBlank()) {
                throw new IllegalArgumentException("keyPrefix must not be blank");
            }
            this.keyPrefix = keyPrefix.endsWith(":") ? keyPrefix : keyPrefix + ":";
            return this;
        }

        public Builder lockTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "timeout");
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("timeout must be positive");
            }
            this.lockTimeoutSeconds = (int) timeout.toSeconds();
            return this;
        }

        /**
         * TTL of a fallback table-lock row (issue #111). Bounds how long a crashed holder's
         * orphaned row can block re-acquisition; default 10 minutes.
         */
        public Builder tableLockTtl(Duration ttl) {
            Objects.requireNonNull(ttl, "ttl");
            if (ttl.isNegative() || ttl.isZero()) {
                throw new IllegalArgumentException("ttl must be positive");
            }
            this.tableLockTtl = ttl;
            return this;
        }

        public JdbcSandboxExecutionGuard build() {
            return new JdbcSandboxExecutionGuard(this);
        }
    }
}
