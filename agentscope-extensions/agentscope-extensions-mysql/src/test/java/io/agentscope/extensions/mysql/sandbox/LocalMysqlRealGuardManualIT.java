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

import com.mysql.cj.jdbc.MysqlDataSource;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NOT picked up by surefire's default includes — run explicitly with {@code -Dtest}.
 *
 * <p>Issue #111 manual verification against a real MySQL 8 server (the local SIT container
 * on 127.0.0.1:13306): the GET_LOCK happy path must keep working unchanged, and the
 * fallback table-lock SQL (DDL, TIMESTAMP column, Timestamp parameter binding, primary-key
 * contention, expiry purge) must be accepted by genuine MySQL syntax. Everything runs in a
 * throwaway database that is dropped afterwards.
 *
 * <p>Credentials come from {@code -Dwinai.it.mysql.url/user/password}.
 */
@DisplayName("JdbcSandboxExecutionGuard against real MySQL (manual)")
class LocalMysqlRealGuardManualIT {

    /** Throwaway lock table inside the existing database; dropped after the run. */
    private static final String TMP_TABLE = "winai_lockcheck_tmp";

    private static DataSource dataSource() {
        MysqlDataSource ds = new MysqlDataSource();
        ds.setURL(System.getProperty("winai.it.mysql.url"));
        ds.setUser(System.getProperty("winai.it.mysql.user"));
        ds.setPassword(System.getProperty("winai.it.mysql.password"));
        return ds;
    }

    @BeforeAll
    static void dropStaleTmpTable() throws SQLException {
        dropTmpTable();
    }

    @AfterAll
    static void dropTmpTable() throws SQLException {
        try (Connection conn = dataSource().getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS " + TMP_TABLE);
        }
    }

    private static JdbcSandboxExecutionGuard guardOnDb() {
        return JdbcSandboxExecutionGuard.builder(dataSource()).build();
    }

    private static SandboxIsolationKey key(String value) {
        return SandboxIsolationKey.resolve(IsolationScope.GLOBAL, null, value).orElseThrow();
    }

    @Test
    @DisplayName("GET_LOCK happy path keeps working on real MySQL (no fallback)")
    void getLockHappyPathUnchanged() throws Exception {
        JdbcSandboxExecutionGuard guard = guardOnDb();
        SandboxLease lease = guard.tryEnter(key("real-mysql-happy"));
        assertNotNull(lease);
        lease.close();
    }

    @Test
    @DisplayName("fallback table-lock SQL is valid on real MySQL")
    void tableLockSqlValidOnRealMysql() throws Exception {
        guardOnDb(); // guard wiring sanity: builder + datasource resolve

        // GET_LOCK works on this server, so the fallback SQL is driven directly with the
        // exact statements the guard uses, against a throwaway table.
        String lockName = "agentscope:sandbox:lock:global:real-fallback";
        String ddl =
                "CREATE TABLE IF NOT EXISTS "
                        + TMP_TABLE
                        + " (lock_name VARCHAR(255) NOT NULL PRIMARY KEY,"
                        + " expires_at TIMESTAMP NULL)";
        String purgeSql = "DELETE FROM " + TMP_TABLE + " WHERE lock_name = ? AND expires_at < ?";
        String insertSql = "INSERT INTO " + TMP_TABLE + " (lock_name, expires_at) VALUES (?, ?)";
        String deleteSql = "DELETE FROM " + TMP_TABLE + " WHERE lock_name = ?";

        try (Connection conn = dataSource().getConnection()) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute(ddl);
            }
            // First insert wins.
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, lockName);
                ps.setTimestamp(2, Timestamp.from(Instant.now().plusSeconds(600)));
                ps.executeUpdate();
            }
            // Duplicate insert (a contender) must be a duplicate-key violation.
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, lockName);
                ps.setTimestamp(2, Timestamp.from(Instant.now().plusSeconds(600)));
                try {
                    ps.executeUpdate();
                    org.junit.jupiter.api.Assertions.fail("expected duplicate-key violation");
                } catch (SQLException e) {
                    String state = e.getSQLState();
                    org.junit.jupiter.api.Assertions.assertTrue(
                            state != null && state.startsWith("23"),
                            "expected SQLSTATE 23xxx, got " + state);
                }
            }
            // Expiry purge passes real MySQL syntax.
            try (PreparedStatement ps = conn.prepareStatement(purgeSql)) {
                ps.setString(1, lockName);
                ps.setTimestamp(2, Timestamp.from(Instant.now().minusSeconds(1)));
                ps.executeUpdate();
            }
            // Release.
            try (PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, lockName);
                ps.executeUpdate();
            }
        }
    }

    private static void assertNotNull(Object o) {
        org.junit.jupiter.api.Assertions.assertNotNull(o);
    }
}
