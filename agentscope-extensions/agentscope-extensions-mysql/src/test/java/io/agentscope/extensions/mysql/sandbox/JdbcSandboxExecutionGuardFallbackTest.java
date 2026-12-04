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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Issue #111: OceanBase MySQL mode has no {@code GET_LOCK()}. When the native call fails
 * with a {@link SQLException}, the guard must fall back to a portable table-based lock
 * instead of failing the sandbox acquisition.
 *
 * <p>{@link ObLikeDataSource} simulates the OB failure: any {@code GET_LOCK} statement
 * explodes with the "function does not exist" style {@link SQLException}; every other
 * statement is passed through to a real in-memory H2 database, so the fallback table-lock
 * path runs against genuine SQL semantics.
 */
@DisplayName("JdbcSandboxExecutionGuard GET_LOCK failure falls back to table lock")
class JdbcSandboxExecutionGuardFallbackTest {

    private static final String LOCK_TABLE = "agentscope_sandbox_locks";

    private DataSource h2;
    private JdbcSandboxExecutionGuard guard;

    @BeforeEach
    void setUp() {
        JdbcDataSource raw = new JdbcDataSource();
        raw.setUrl(
                "jdbc:h2:mem:"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        raw.setUser("sa");
        raw.setPassword("");
        this.h2 = raw;
        this.guard = JdbcSandboxExecutionGuard.builder(new ObLikeDataSource(raw)).build();
    }

    private static SandboxIsolationKey key(String value) {
        return SandboxIsolationKey.resolve(IsolationScope.GLOBAL, null, value).orElseThrow();
    }

    private int lockRowCount() throws SQLException {
        try (Connection conn = h2.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + LOCK_TABLE)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    @DisplayName("GET_LOCK SQLException falls back to table lock and acquires")
    void fallbackToTableLockWhenGetLockThrows() throws Exception {
        SandboxLease lease = guard.tryEnter(key("fallback-agent"));
        assertNotNull(lease, "fallback lease must be acquired when GET_LOCK is unavailable");
        assertEquals(1, lockRowCount(), "lock row must be present while held");
        lease.close();
    }

    @Test
    @DisplayName("lease close deletes the fallback lock row")
    void leaseCloseDeletesLockRow() throws Exception {
        SandboxLease lease = guard.tryEnter(key("release-agent"));
        assertEquals(1, lockRowCount(), "lock row must be present while held");
        lease.close();
        assertEquals(0, lockRowCount(), "lock row must be deleted on release");
    }

    @Test
    @DisplayName("fallback lock is mutually exclusive and frees up after release")
    void fallbackLockIsMutuallyExclusive() throws Exception {
        var contenderGuard =
                JdbcSandboxExecutionGuard.builder(new ObLikeDataSource(h2))
                        .lockTimeout(Duration.ofSeconds(1))
                        .build();

        SandboxIsolationKey k = key("mutex-agent");
        SandboxLease held = guard.tryEnter(k);
        try {
            assertThrows(
                    InterruptedException.class,
                    () -> contenderGuard.tryEnter(k),
                    "contender must time out while the fallback lock is held");
        } finally {
            held.close();
        }
        // Freed up: the contender can acquire now.
        SandboxLease acquired = contenderGuard.tryEnter(k);
        acquired.close();
    }

    @Test
    @DisplayName("expired fallback row is purged so the key becomes acquirable")
    void expiredRowIsPurgedAndAcquirable() throws Exception {
        // Take the lock, then backdate its expiry — the state a crashed holder leaves behind.
        guard.tryEnter(key("expired-agent"));
        setSoleRowExpiryTo(Instant.now().minusSeconds(60).toEpochMilli());
        // Simulate the crash: the lease is never closed, the row stays.

        SandboxLease lease = guard.tryEnter(key("expired-agent"));
        assertNotNull(lease, "expired orphaned row must not block acquisition");
        lease.close();
        assertEquals(0, lockRowCount(), "row must be gone after release");
    }

    @Test
    @DisplayName("unexpired fallback row keeps excluding contenders")
    void unexpiredRowKeepsExcluding() throws Exception {
        guard.tryEnter(key("live-agent"));
        // Extend the row well within TTL; the holder is abandoned (crash simulation).
        setSoleRowExpiryTo(Instant.now().plusSeconds(600).toEpochMilli());

        var contenderGuard =
                JdbcSandboxExecutionGuard.builder(new ObLikeDataSource(h2))
                        .lockTimeout(Duration.ofSeconds(1))
                        .build();
        assertThrows(
                InterruptedException.class,
                () -> contenderGuard.tryEnter(key("live-agent")),
                "unexpired row must keep excluding contenders");
    }

    @Test
    @DisplayName("late close of a TTL-overrun holder does not delete the successor's row")
    void lateCloseDoesNotDeleteSuccessorsRow() throws Exception {
        SandboxLease overrunHolder = guard.tryEnter(key("ttl-overrun-agent"));
        // The holder overran its TTL; its row expired and a successor purged + re-acquired.
        setSoleRowExpiryTo(Instant.now().minusSeconds(1).toEpochMilli());
        SandboxLease successor = guard.tryEnter(key("ttl-overrun-agent"));

        // The stale holder finally closes — it must leave the successor's row alone.
        overrunHolder.close();
        assertEquals(1, lockRowCount(), "successor's lock row must survive the stale close");

        successor.close();
        assertEquals(0, lockRowCount(), "successor's own close must delete its row");
    }

    @Test
    @DisplayName("contender polling eventually acquires after the holder releases")
    void contenderPollingEventuallyAcquires() throws Exception {
        var contenderGuard =
                JdbcSandboxExecutionGuard.builder(new ObLikeDataSource(h2))
                        .lockTimeout(Duration.ofSeconds(5))
                        .build();
        SandboxIsolationKey k = key("poll-agent");

        SandboxLease held = guard.tryEnter(k);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<SandboxLease> contender =
                    pool.submit(
                            () -> {
                                SandboxLease lease = contenderGuard.tryEnter(k);
                                lease.close();
                                return lease;
                            });
            // Let the contender hit the duplicate-key branch and start backing off, then
            // free the lock — the retry loop must pick the row up and acquire.
            Thread.sleep(300);
            held.close();
            assertNotNull(contender.get(10, TimeUnit.SECONDS), "contender must eventually acquire");
        } finally {
            pool.shutdownNow();
        }
    }

    private void setSoleRowExpiryTo(long epochMillis) throws Exception {
        try (Connection conn = h2.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement("UPDATE " + LOCK_TABLE + " SET expires_at = ?")) {
            ps.setLong(1, epochMillis);
            assertEquals(1, ps.executeUpdate(), "exactly one lock row must exist");
        }
    }

    /**
     * Wraps an H2 {@link DataSource} so that any {@code GET_LOCK} statement fails the way
     * OceanBase does (function does not exist); everything else passes through untouched.
     */
    private static final class ObLikeDataSource implements DataSource {

        private final DataSource delegate;

        ObLikeDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return proxy(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return proxy(delegate.getConnection(username, password));
        }

        private static Connection proxy(Connection raw) {
            return (Connection)
                    Proxy.newProxyInstance(
                            ObLikeDataSource.class.getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (p, method, args) -> {
                                try {
                                    if ("prepareStatement".equals(method.getName())) {
                                        String sql = (String) args[0];
                                        if (sql.toUpperCase().contains("GET_LOCK")) {
                                            // OB rejects GET_LOCK statements outright
                                            // ("function does not exist").
                                            return poisonStatement(sql);
                                        }
                                        return method.invoke(raw, args);
                                    }
                                    return method.invoke(raw, args);
                                } catch (java.lang.reflect.InvocationTargetException e) {
                                    Throwable cause = e.getCause();
                                    if (cause instanceof SQLException sqlEx) {
                                        throw sqlEx;
                                    }
                                    throw e;
                                }
                            });
        }

        /** A statement whose execution fails the way OB fails GET_LOCK; lifecycle is benign. */
        private static PreparedStatement poisonStatement(String sql) {
            SQLException rejection =
                    new SQLException("Function \"GET_LOCK\" not found", "42000", 1305);
            return (PreparedStatement)
                    Proxy.newProxyInstance(
                            ObLikeDataSource.class.getClassLoader(),
                            new Class<?>[] {PreparedStatement.class},
                            (p, method, args) -> {
                                String name = method.getName();
                                if (name.startsWith("execute")) {
                                    throw rejection;
                                }
                                // setXxx/close/getXXX etc. succeed locally — the rejection
                                // mirrors a server-side "function does not exist" error.
                                Class<?> rt = method.getReturnType();
                                if (rt == boolean.class) {
                                    return false;
                                }
                                if (rt == int.class) {
                                    return 0;
                                }
                                return null;
                            });
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }

        @Override
        public java.io.PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public java.util.logging.Logger getParentLogger()
                throws java.sql.SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }
    }
}
