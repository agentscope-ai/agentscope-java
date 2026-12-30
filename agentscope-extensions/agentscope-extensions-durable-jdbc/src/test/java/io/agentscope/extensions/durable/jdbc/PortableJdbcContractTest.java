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
package io.agentscope.extensions.durable.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.contract.SessionBackendContract;
import io.agentscope.durable.contract.UserApiContract;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Runs on H2 by default or on an isolated schema per test with -Ddurable.test.mysqlUrl. */
class PortableJdbcContractTest {
    @RegisterExtension final Database database = new Database();

    @Nested
    class Sessions extends SessionBackendContract {
        @Override
        protected boolean expectedSharedAcrossHosts() {
            return System.getProperty("durable.test.mysqlUrl") != null;
        }

        @Override
        protected RecordStore openStore() {
            return database.open();
        }
    }

    @Nested
    class Users extends UserApiContract {
        @Override
        protected SessionBackend openBackend() {
            return new TransactionalSessionBackend(database.open());
        }
    }

    @Test
    void longMultibyteWorkIdsRemainDistinctAtTheLastByte() {
        try (var records = database.open()) {
            String scope = "界".repeat(512);
            String queue = "列".repeat(256);
            String prefix = "项".repeat(511);
            records.transaction(
                    scope,
                    tx -> {
                        tx.put("", DurableJson.value("root"));
                        tx.put(scope, DurableJson.value("part"));
                        tx.schedule(queue, prefix + "A", 1, DurableJson.value("first"));
                        tx.schedule(queue, prefix + "B", 1, DurableJson.value("second"));
                        return null;
                    });
            assertEquals(
                    List.of(prefix + "A", prefix + "B"),
                    records.ready(queue, scope, 2).stream().map(RecordStore.Work::workId).toList());
        }
    }

    @Test
    void scansInUtf8OrderAndPreservesCase() {
        try (var records = database.open()) {
            var keys = List.of("A", "a", "中", "\uE000", "😀");
            records.transaction(
                    "scope",
                    tx -> {
                        for (String k : keys) tx.put(k, DurableJson.value(k));
                        return null;
                    });
            records.transaction(
                    "scope",
                    tx -> {
                        assertEquals(keys, tx.keys("", null, 10));
                        assertEquals(keys.subList(4, 5), tx.keys("", "\uE000", 1));
                        assertEquals(DurableJson.value("中"), tx.floor("", "中"));
                        return null;
                    });
        }
    }

    @Test
    void snapshotKeepsUnreadPartsAtTheRootVersion() {
        try (var records = database.open()) {
            ScopedWorkStoreTest.assertConsistentSnapshot(records);
        }
    }

    @Test
    void h2SnapshotRestoresPooledIsolationAfterSuccessAndFailure() throws Exception {
        assumeTrue(System.getProperty("durable.test.mysqlUrl") == null);
        try (var ignored = database.open()) {
            var pool = ((JdbcDataSource) database.source).getPooledConnection();
            try {
                var source = mock(DataSource.class);
                when(source.getConnection()).thenAnswer(call -> pool.getConnection());
                var dialect =
                        AbstractJdbcDialect.from(database.source)
                                .enableBaseTables(false)
                                .enableDurableTables(true)
                                .build();
                try (var records = new JdbcRecordStore(source, dialect, false)) {
                    records.snapshot("read", tx -> tx.get(""));
                    try (var next = pool.getConnection()) {
                        assertEquals(
                                Connection.TRANSACTION_READ_COMMITTED,
                                next.getTransactionIsolation());
                    }
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    records.snapshot(
                                            "read",
                                            tx -> {
                                                throw new IllegalStateException("abort snapshot");
                                            }));
                    try (var next = pool.getConnection()) {
                        assertEquals(
                                Connection.TRANSACTION_READ_COMMITTED,
                                next.getTransactionIsolation());
                    }
                }
            } finally {
                pool.close();
            }
        }
    }

    @Test
    void h2ClockAdvancesAcrossASecondScopeLockWait() throws Exception {
        assumeTrue(System.getProperty("durable.test.mysqlUrl") == null);
        var worker = Executors.newSingleThreadExecutor();
        try (var records = database.open();
                var blocker = database.source.getConnection();
                var sql = blocker.createStatement()) {
            records.transaction(
                    "thread",
                    tx -> {
                        tx.put("", DurableJson.value(true));
                        return null;
                    });
            blocker.setAutoCommit(false);
            try (var row =
                    sql.executeQuery(
                            "SELECT payload FROM durable_records WHERE record_key='thread' FOR"
                                    + " UPDATE")) {
                assertTrue(row.next());
            }
            var entered = new CountDownLatch(1);
            var waiting =
                    worker.submit(
                            () ->
                                    records.transaction(
                                            "catalogue",
                                            tx -> {
                                                entered.countDown();
                                                return tx.scope("thread").now();
                                            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiting.get(200, TimeUnit.MILLISECONDS));
            long beforeUnlock;
            // Use a fresh transaction as an independent clock while the blocker holds the row.
            try (var observer = database.source.getConnection();
                    var query = observer.createStatement();
                    var row =
                            query.executeQuery(
                                    "SELECT DATEDIFF('MILLISECOND', TIMESTAMP WITH TIME ZONE"
                                            + " '1970-01-01 00:00:00+00', CURRENT_TIMESTAMP)")) {
                assertTrue(row.next());
                beforeUnlock = row.getLong(1);
            }
            blocker.commit();
            assertTrue(waiting.get(5, TimeUnit.SECONDS) >= beforeUnlock);
        } finally {
            worker.shutdownNow();
        }
    }

    static final class Database implements AfterEachCallback {
        private final String schema = "durable_" + UUID.randomUUID().toString().replace("-", "");
        private Connection owner;
        private DataSource source;
        private boolean mysql;

        RecordStore open() {
            if (source == null) {
                try {
                    String url = System.getProperty("durable.test.mysqlUrl");
                    if (url == null) {
                        var h2 = new JdbcDataSource();
                        h2.setURL("jdbc:h2:mem:" + schema);
                        owner = h2.getConnection();
                        source = h2;
                    } else {
                        var db = new com.mysql.cj.jdbc.MysqlDataSource();
                        db.setUrl(url);
                        owner = db.getConnection();
                        try (var sql = owner.createStatement()) {
                            sql.execute("CREATE DATABASE " + schema);
                        }
                        mysql = true;
                        var scoped = new com.mysql.cj.jdbc.MysqlDataSource();
                        int query = url.indexOf('?');
                        String base = query < 0 ? url : url.substring(0, query);
                        scoped.setUrl(
                                base.substring(0, base.lastIndexOf('/') + 1)
                                        + schema
                                        + (query < 0 ? "" : url.substring(query)));
                        source = scoped;
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }
            var dialect =
                    AbstractJdbcDialect.from(source)
                            .enableBaseTables(false)
                            .enableDurableTables(true)
                            .build();
            return new JdbcRecordStore(source, dialect, false);
        }

        @Override
        public void afterEach(ExtensionContext context) throws SQLException {
            if (owner == null) return;
            try (Connection c = owner) {
                if (mysql)
                    try (var sql = c.createStatement()) {
                        sql.execute("DROP DATABASE " + schema);
                    }
            }
        }
    }
}
