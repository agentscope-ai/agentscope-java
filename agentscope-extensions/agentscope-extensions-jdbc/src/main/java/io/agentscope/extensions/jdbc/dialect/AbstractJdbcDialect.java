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
package io.agentscope.extensions.jdbc.dialect;

import io.agentscope.extensions.jdbc.dialect.table.DurableRecordDialect;
import io.agentscope.extensions.jdbc.dialect.table.SessionStateDialect;
import io.agentscope.extensions.jdbc.dialect.table.SkillDialect;
import io.agentscope.extensions.jdbc.dialect.table.SkillResourcesDialect;
import io.agentscope.extensions.jdbc.dialect.table.SnapshotDialect;
import io.agentscope.extensions.jdbc.dialect.table.StoreDialect;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Aggregate dialect abstract class — implements all table-domain interfaces and the
 * {@link SandboxLockStrategy} contract.
 *
 * <p>Holds a unified table prefix and per-table name overrides. Vendor classes
 * extend this class and override only the methods where their SQL diverges from
 * ANSI defaults. Lock behavior is also overridable: the default {@link #tryEnter}
 * uses a portable table-based lock; vendor dialects with native advisory locks
 * (e.g. MySQL {@code GET_LOCK}, PostgreSQL {@code pg_try_advisory_lock}) override
 * {@code tryEnter}.
 *
 * <p>Table-name resolution priority: <strong>per-table override &gt; prefix + base</strong>.
 * The {@code final} resolution methods lock the logic in the base class; vendor
 * dialects inherit them and read the assembled names.
 *
 * <p>Fields are mutable at assembly time (set by {@link AbstractJdbcDialectBuilder})
 * and effectively read-only after {@code build()} returns.
 *
 * <h2>Auto-detection</h2>
 *
 * <p>{@link #from(DataSource)} returns a {@link AbstractJdbcDialectBuilder} that uses JDK
 * SPI ({@link java.util.ServiceLoader}) to discover all dialect implementations on the
 * classpath. Dialects are sorted by {@link #getOrder()} (ascending) then by inheritance
 * depth (child before parent). The first dialect whose {@link #supports(DatabaseMetaData)}
 * returns {@code true} wins.
 *
 * @author shanhongyu
 */
public abstract class AbstractJdbcDialect
        implements DurableRecordDialect,
                StoreDialect,
                SessionStateDialect,
                SnapshotDialect,
                SkillDialect,
                SkillResourcesDialect,
                SandboxLockStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(AbstractJdbcDialect.class);

    private String tablePrefix = "agentscope_";
    private String storeTableNameOverride;
    private String sessionStateTableNameOverride;
    private String snapshotTableNameOverride;
    private String skillTableNameOverride;
    private String skillResourcesTableNameOverride;

    /** Whether the base table group (store, sessions, snapshots) joins schema work; default true. */
    private boolean baseTablesEnabled = true;

    /** Whether the skill table group (skills, skill_resources) joins schema work; default false. */
    private boolean skillTablesEnabled;

    private boolean durableTablesEnabled;

    private DataSource dataSource;

    /**
     * Whether the lock table has been created for this dialect instance. Guards the
     * {@code CREATE TABLE IF NOT EXISTS} DDL so it runs once per instance instead of on
     * every {@link #tryEnter(String, int)} acquisition. Cannot be static: each instance
     * (and each fresh in-memory database in tests) needs its own idempotent create.
     *
     * <p>Volatile so a thread that observes {@code true} is guaranteed to see the DDL
     * committed by the thread that ran it, avoiding a JMM data race when two threads
     * acquire locks concurrently.
     */
    private volatile boolean lockTableEnsured;

    // ------------------------------------------------------------------
    //  Final table-name resolution (override > prefix + base)
    // ------------------------------------------------------------------

    @Override
    public final String storeTableName() {
        return Objects.requireNonNullElseGet(
                storeTableNameOverride, () -> tablePrefix + StoreDialect.super.storeTableName());
    }

    @Override
    public final String sessionStateTableName() {
        return Objects.requireNonNullElseGet(
                sessionStateTableNameOverride,
                () -> tablePrefix + SessionStateDialect.super.sessionStateTableName());
    }

    @Override
    public final String snapshotTableName() {
        return Objects.requireNonNullElseGet(
                snapshotTableNameOverride,
                () -> tablePrefix + SnapshotDialect.super.snapshotTableName());
    }

    @Override
    public final String skillTableName() {
        return Objects.requireNonNullElseGet(
                skillTableNameOverride, () -> tablePrefix + SkillDialect.super.skillTableName());
    }

    @Override
    public final String skillResourcesTableName() {
        return Objects.requireNonNullElseGet(
                skillResourcesTableNameOverride,
                () -> tablePrefix + SkillResourcesDialect.super.skillResourcesTableName());
    }

    // ------------------------------------------------------------------
    //  All-table DDL collection (centralized for builder)
    // ------------------------------------------------------------------

    /**
     * Collects each enabled table's create-schema DDL keyed by resolved table name — the
     * single source the builder both executes and validates against, so a table added here
     * is created and checked without further wiring. Each table-domain method may return
     * one or more statements (e.g. {@code CREATE TABLE} plus a secondary {@code CREATE
     * INDEX}), so no vendor is constrained to a single SQL statement per table.
     *
     * <p>Insertion-ordered (store → sessions → snapshots → skills → skill_resources, minus
     * disabled groups); overrides should preserve that (e.g. {@link LinkedHashMap}) so DDL
     * execution stays deterministic — the resources table must follow the skill table it
     * references.
     *
     * @return resolved table name → that table's DDL statements
     */
    protected Map<String, List<String>> createTableDdls() {
        Map<String, List<String>> ddls = new LinkedHashMap<>();
        if (baseTablesEnabled) {
            putDdls(ddls, storeTableName(), storeCreateTableDdls());
            putDdls(ddls, sessionStateTableName(), sessionStateCreateTableDdls());
            putDdls(ddls, snapshotTableName(), snapshotCreateTableDdls());
        }
        if (skillTablesEnabled) {
            putDdls(ddls, skillTableName(), skillCreateTableDdls());
            putDdls(ddls, skillResourcesTableName(), skillResourcesCreateTableDdls());
        }
        if (durableTablesEnabled) {
            durableTableDdls().forEach((name, statements) -> putDdls(ddls, name, statements));
        }
        return ddls;
    }

    /** Executes one table's reference DDL, unless the vendor needs a specialized bootstrap. */
    protected void executeTableDdls(Statement statement, String tableName, List<String> ddls)
            throws SQLException {
        for (String ddl : ddls) {
            statement.execute(ddl);
        }
    }

    /**
     * Puts one domain's DDL, refusing a table name already claimed by another domain — a
     * collision would silently drop one domain's creation and validation.
     *
     * @param ddls the map under construction
     * @param tableName the domain's resolved table name
     * @param statements the domain's DDL statements
     * @throws IllegalStateException when another domain already uses {@code tableName}
     */
    private static void putDdls(
            Map<String, List<String>> ddls, String tableName, List<String> statements) {
        if (ddls.put(tableName, statements) != null) {
            throw new IllegalStateException(
                    "Duplicate JDBC table name '"
                            + tableName
                            + "': each table domain needs a distinct table name");
        }
    }

    // ------------------------------------------------------------------
    //  Package-private setters (builder assembly only)
    // ------------------------------------------------------------------

    final void tablePrefix(String tablePrefix) {
        this.tablePrefix = tablePrefix;
    }

    final void storeTableName(String tableName) {
        this.storeTableNameOverride = tableName;
    }

    final void sessionStateTableName(String tableName) {
        this.sessionStateTableNameOverride = tableName;
    }

    final void snapshotTableName(String tableName) {
        this.snapshotTableNameOverride = tableName;
    }

    final void skillTableName(String tableName) {
        this.skillTableNameOverride = tableName;
    }

    final void skillResourcesTableName(String tableName) {
        this.skillResourcesTableNameOverride = tableName;
    }

    final void baseTablesEnabled(boolean enabled) {
        this.baseTablesEnabled = enabled;
    }

    final void skillTablesEnabled(boolean enabled) {
        this.skillTablesEnabled = enabled;
    }

    /** Whether the base table group is enabled for this instance's schema work. */
    public boolean isBaseTablesEnabled() {
        return baseTablesEnabled;
    }

    /** Whether the skill table group is enabled for this instance's schema work. */
    public boolean isSkillTablesEnabled() {
        return skillTablesEnabled;
    }

    /**
     * Binds the DataSource used for lock acquisition. Called by the builder and
     * {@code JdbcDistributedStore}; not intended for direct application use.
     *
     * <p>If a different DataSource was already bound (e.g. the one the dialect was built
     * with), the replacement is logged so callers notice a mismatched
     * {@code JdbcDistributedStore.create(dataSource, dialect)}.
     */
    public void bindDataSource(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (this.dataSource != null && this.dataSource != dataSource) {
            LOG.warn(
                    "Replacing already-bound DataSource {} with {} — the dialect's lock "
                            + "strategy will use the new one",
                    this.dataSource,
                    dataSource);
        }
        this.dataSource = dataSource;
    }

    /** Returns the bound DataSource (for vendor lock implementations). */
    protected DataSource getDataSource() {
        if (dataSource == null) {
            throw new IllegalStateException(
                    "DataSource not bound; use AbstractJdbcDialect.from(ds).build()"
                            + " or JdbcDistributedStore.create(ds)");
        }
        return dataSource;
    }

    /**
     * Closes a JDBC connection quietly, returning it to the pool when pooled. Null-safe; a close
     * failure is logged at debug level rather than propagated. Intended for vendor dialects that
     * acquire a dedicated lock connection in their {@code tryEnter} implementation.
     */
    public static void closeConnection(Connection con) {
        if (con != null) {
            try {
                con.close();
            } catch (SQLException ex) {
                LOG.debug("Could not close JDBC Connection", ex);
            } catch (Throwable ex) {
                LOG.debug("Unexpected exception on closing JDBC Connection", ex);
            }
        }
    }

    /** Closes a JDBC statement quietly. Null-safe; failures are logged, not propagated. */
    public static void closeStatement(Statement stmt) {
        if (stmt != null) {
            try {
                stmt.close();
            } catch (SQLException ex) {
                LOG.trace("Could not close JDBC Statement", ex);
            } catch (Throwable ex) {
                LOG.trace("Unexpected exception on closing JDBC Statement", ex);
            }
        }
    }

    /** Closes a JDBC result set quietly. Null-safe; failures are logged, not propagated. */
    public static void closeResultSet(ResultSet rs) {
        if (rs != null) {
            try {
                rs.close();
            } catch (SQLException ex) {
                LOG.trace("Could not close JDBC ResultSet", ex);
            } catch (Throwable ex) {
                LOG.trace("Unexpected exception on closing JDBC ResultSet", ex);
            }
        }
    }

    // ------------------------------------------------------------------
    //  Vendor contract
    // ------------------------------------------------------------------

    /**
     * Whether this dialect supports the target database.
     *
     * @param metaData JDBC metadata (connection stays open)
     * @return true if this dialect handles the database
     * @throws SQLException if metadata reading fails
     */
    public abstract boolean supports(DatabaseMetaData metaData) throws SQLException;

    /**
     * Detection priority (lower wins). Default 100.
     */
    public int getOrder() {
        return 100;
    }

    // ------------------------------------------------------------------
    //  SandboxLockStrategy — default table-based implementation
    // ------------------------------------------------------------------

    private static final int INITIAL_BACKOFF_MS = 50;
    private static final int MAX_BACKOFF_MS = 1000;

    /** Lock table name, derived from the table prefix. */
    protected String lockTableName() {
        return tablePrefix + "distributed_locks";
    }

    @Override
    public SandboxLease tryEnter(String lockName, int timeoutSeconds) throws InterruptedException {
        Objects.requireNonNull(lockName, "lockName");
        if (timeoutSeconds < 0) {
            throw new IllegalArgumentException("timeoutSeconds must be non-negative");
        }
        DataSource ds = getDataSource();

        ensureLockTable(ds);
        String insertSql = "INSERT INTO " + lockTableName() + " (lock_name) VALUES (?)";
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        int backoff = INITIAL_BACKOFF_MS;

        while (true) {
            try (Connection conn = ds.getConnection();
                    PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, lockName);
                ps.executeUpdate();
                LOG.debug("[table-lock] Acquired '{}'", lockName);
                return TableLease.acquire(ds, lockTableName(), lockName);
            } catch (SQLException e) {
                if (!isDuplicateKey(e)) {
                    throw new RuntimeException(
                            "Failed to acquire table-based lock: " + lockName, e);
                }
                if (System.currentTimeMillis() >= deadline) {
                    throw new InterruptedException(
                            "Timed out waiting for table-based lock: "
                                    + lockName
                                    + " (timeout="
                                    + timeoutSeconds
                                    + "s)");
                }
                Thread.sleep(backoff);
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            }
        }
    }

    private void ensureLockTable(DataSource ds) {
        if (lockTableEnsured) {
            return;
        }
        String ddl =
                "CREATE TABLE IF NOT EXISTS "
                        + lockTableName()
                        + " (lock_name VARCHAR(255) NOT NULL PRIMARY KEY)";
        try (Connection conn = ds.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute(ddl);
            lockTableEnsured = true;
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to initialize lock table: " + lockTableName(), e);
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        String state = e.getSQLState();
        if (state != null && state.startsWith("23")) {
            // 23xxx = integrity constraint violation in SQL:2003
            return true;
        }
        // SQLite reports constraint violations as errorCode=19 with a null SQLSTATE.
        String className = e.getClass().getName();
        return e.getErrorCode() == 19 && className.startsWith("org.sqlite.");
    }

    /** Lease backed by a DELETE on the lock table. */
    private static final class TableLease implements SandboxLease {

        private final DataSource dataSource;
        private final String lockTableName;
        private final String lockName;

        // Keep the optional Harness lease implementation out of dialect class verification.
        static SandboxLease acquire(DataSource dataSource, String lockTableName, String lockName) {
            return new TableLease(dataSource, lockTableName, lockName);
        }

        TableLease(DataSource dataSource, String lockTableName, String lockName) {
            this.dataSource = dataSource;
            this.lockTableName = lockTableName;
            this.lockName = lockName;
        }

        @Override
        public void close() {
            String deleteSql = "DELETE FROM " + lockTableName + " WHERE lock_name = ?";
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, lockName);
                ps.executeUpdate();
                LOG.debug("[table-lock] Released '{}'", lockName);
            } catch (SQLException e) {
                LOG.warn("[table-lock] Failed to release '{}': {}", lockName, e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    //  Entry point
    // ------------------------------------------------------------------

    /**
     * Entry point for auto-detection. Returns a builder for chainable configuration.
     */
    public static AbstractJdbcDialectBuilder from(DataSource dataSource) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource cannot be null");
        }
        return new AbstractJdbcDialectBuilder(dataSource);
    }

    final void durableTablesEnabled(boolean enabled) {
        durableTablesEnabled = enabled;
    }

    /** Whether the fixed-name Durable tables were initialized or validated. */
    public boolean isDurableTablesEnabled() {
        return durableTablesEnabled;
    }
}
