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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Multiple Thread work items commit with their Session, without replacing sibling work. */
class ScopedWorkStoreTest {
    @TempDir Path directory;
    private final String postgresUrl = System.getProperty("durable.test.jdbcUrl");
    private String schema;
    private JdbcRecordStore.Connections connections;
    private JdbcRecordStore.Dialect dialect;
    private JdbcRecordStore store;

    @BeforeEach
    void open() throws Exception {
        if (postgresUrl == null) {
            dialect = JdbcRecordStore.Dialect.SQLITE;
            connections =
                    () ->
                            DriverManager.getConnection(
                                    "jdbc:sqlite:" + directory.resolve("work.db"));
        } else {
            dialect = JdbcRecordStore.Dialect.POSTGRESQL;
            schema = "durable_work_" + UUID.randomUUID().toString().replace("-", "");
            try (var c = DriverManager.getConnection(postgresUrl);
                    var s = c.createStatement()) {
                s.execute("CREATE SCHEMA " + schema);
            }
            var properties = new Properties();
            properties.setProperty("currentSchema", schema);
            connections = () -> DriverManager.getConnection(postgresUrl, properties);
        }
        store = new JdbcRecordStore(connections, dialect);
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
        if (schema != null)
            try (var c = DriverManager.getConnection(postgresUrl);
                    var s = c.createStatement()) {
                s.execute("DROP SCHEMA " + schema + " CASCADE");
            }
    }

    @Test
    void prefixBoundsCoverSupplementarySuffixesAndCarryPastMaximalScalars() {
        String max = Character.toString(Character.MAX_CODE_POINT);
        String prefix = "literal_%:" + max;
        store.transaction(
                "unicode",
                tx -> {
                    for (var key :
                            List.of(
                                    prefix,
                                    prefix + max,
                                    "literal_%;",
                                    "a\uD7FF",
                                    "a\uE000",
                                    max,
                                    max + "x")) tx.put(key, DurableJson.value(1));
                    assertEquals(List.of(prefix, prefix + max), tx.keys(prefix, null, 10));
                    assertEquals(List.of(prefix + max), tx.keys(prefix, prefix, 1));
                    assertEquals(List.of("a\uD7FF"), tx.keys("a\uD7FF", null, 10));
                    assertEquals(List.of(max, max + "x"), tx.keys(max, null, 10));
                    return null;
                });
    }

    @Test
    void coldReadsVerifyMixedCompressedAndRawChunksAndRejectTruncatedData() {
        var objects = new RecordObjectStore(store);
        byte[] bytes = new byte[2 * 1024 * 1024];
        byte[] random = new byte[1024 * 1024];
        new java.util.Random(43).nextBytes(random);
        System.arraycopy(random, 0, bytes, random.length, random.length);
        var ref = objects.put(ObjectStore.digest(new byte[0]), bytes);
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, new RecordObjectStore(store).read(ref));
        store.transaction(
                "object:" + ref.key(),
                tx -> {
                    String encoded = tx.get("chunk:0").asText();
                    assertTrue(encoded.startsWith("~"));
                    assertFalse(tx.get("chunk:1").asText().startsWith("~"));
                    tx.put(
                            "chunk:0",
                            DurableJson.value(encoded.substring(0, encoded.length() - 4)));
                    return null;
                });
        assertThrows(DurableException.class, () -> new RecordObjectStore(store).read(ref));
    }

    @Test
    void immutableChunkHitsAvoidDatabaseTransactionsAndNeverExposeCachedBytes() throws Exception {
        var borrows = new java.util.concurrent.atomic.AtomicInteger();
        try (var counted =
                new JdbcRecordStore(
                        () -> {
                            borrows.incrementAndGet();
                            return connections.open();
                        },
                        dialect,
                        false)) {
            var objects = new RecordObjectStore(counted);
            byte[] value = {1, 2, 3};
            var scope = ObjectStore.digest(new byte[0]);
            var ref = objects.put(scope, value);
            int afterCommit = borrows.get();
            value[0] = 9;
            objects.read(ref)[1] = 9;
            assertEquals(ref, objects.put(scope, new byte[] {1, 2, 3}));
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    new byte[] {1, 2, 3}, objects.read(ref));
            assertEquals(afterCommit, borrows.get());
            var cold = new RecordObjectStore(counted);
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    new byte[] {1, 2, 3}, cold.read(ref));
            assertEquals(afterCommit + 1, borrows.get());
        }
    }

    @Test
    void readyBatchPrefetchUsesEachScopesOwnCursorAndKeepsMissingPartsAbsent() {
        for (var key : List.of("alpha", "beta")) {
            store.transaction(
                    key,
                    tx -> {
                        var next = key.equals("alpha") ? "event:2" : "event:7";
                        tx.put("", DurableJson.value(next));
                        tx.put(next, DurableJson.value(key));
                        tx.put("event:1", DurableJson.value("older"));
                        tx.schedule("events", key, 0, DurableJson.value(key));
                        return null;
                    });
        }
        var rows =
                store.claimReady(
                        "events",
                        2,
                        root -> List.of(root.asText(), "absent"),
                        (work, tx) -> {
                            var next = tx.get("").asText();
                            assertNull(tx.get("absent"));
                            return tx.get(next).asText();
                        });
        assertEquals(List.of("alpha", "beta"), rows.stream().sorted().toList());
    }

    @Test
    void batchSeedsKeepExistingStateAndRollbackAllCursorUpdates() {
        var seed =
                new RecordStore.ScopeSeed(
                        "a",
                        now ->
                                new RecordStore.InitialScope(
                                        DurableJson.value("admitted"),
                                        List.of(
                                                new RecordStore.Part(
                                                        "event", DurableJson.value(1))),
                                        List.of(
                                                new RecordStore.InitialWork(
                                                        "outbox",
                                                        "0",
                                                        now,
                                                        DurableJson.value("event")))));
        assertTrue(store.createScopes(List.of(seed), "test.seed").isEmpty());
        store.transaction(
                "a",
                tx -> {
                    tx.put("", DurableJson.value("cancelled"));
                    return null;
                });
        assertEquals(
                DurableJson.value("cancelled"),
                store.createScopes(List.of(seed), "test.redelivery").get("a"));
        assertEquals(DurableJson.value(1), store.snapshot("a", tx -> tx.get("event")));
        assertEquals(1, store.ready("outbox", 10).size());

        assumeTrue(dialect == JdbcRecordStore.Dialect.POSTGRESQL);
        store.createScopes(
                List.of(
                        new RecordStore.ScopeSeed(
                                "b",
                                now ->
                                        new RecordStore.InitialScope(
                                                DurableJson.value("admitted"),
                                                List.of(),
                                                List.of()))),
                "test.seed");
        assertThrows(
                IllegalStateException.class,
                () ->
                        store.mutateScopes(
                                List.of("a", "b"),
                                "test.confirm",
                                (key, tx) -> {
                                    tx.put("", DurableJson.value("confirmed"));
                                    if (key.equals("b"))
                                        throw new IllegalStateException("interrupted batch");
                                    return key;
                                }));
        assertEquals(DurableJson.value("cancelled"), store.snapshot("a", tx -> tx.get("")));
        assertEquals(DurableJson.value("admitted"), store.snapshot("b", tx -> tx.get("")));
        store.mutateScopes(
                List.of("a", "b"),
                "test.confirm",
                (key, tx) -> {
                    tx.put("", DurableJson.value("confirmed"));
                    return key;
                });
        assertEquals(DurableJson.value("confirmed"), store.snapshot("a", tx -> tx.get("")));
        assertEquals(DurableJson.value("confirmed"), store.snapshot("b", tx -> tx.get("")));
    }

    @Test
    void parallelPostgresClaimersSkipAnAlreadyLockedExecution() throws Exception {
        assumeTrue(dialect == JdbcRecordStore.Dialect.POSTGRESQL);
        var seeds =
                List.of("a", "b").stream()
                        .map(
                                key ->
                                        new RecordStore.ScopeSeed(
                                                key,
                                                now ->
                                                        new RecordStore.InitialScope(
                                                                DurableJson.value("ready"),
                                                                List.of(),
                                                                List.of(
                                                                        new RecordStore.InitialWork(
                                                                                "outbox",
                                                                                "0",
                                                                                1,
                                                                                DurableJson.value(
                                                                                        key))))))
                        .toList();
        assertTrue(store.createScopes(seeds, "test.seed").isEmpty());
        var running = Executors.newSingleThreadExecutor();
        var firstLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var first =
                    running.submit(
                            () ->
                                    store.claimReady(
                                            "outbox",
                                            1,
                                            (work, tx) -> {
                                                firstLocked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                    throw new AssertionError(interrupted);
                                                }
                                                tx.schedule(
                                                        "outbox",
                                                        "0",
                                                        Long.MAX_VALUE,
                                                        work.value());
                                                return work.scope();
                                            }));
            assertTrue(firstLocked.await(5, TimeUnit.SECONDS));
            assertEquals(
                    List.of("b"),
                    store.claimReady(
                            "outbox",
                            1,
                            (work, tx) -> {
                                tx.schedule("outbox", "0", Long.MAX_VALUE, work.value());
                                return work.scope();
                            }));
            release.countDown();
            assertEquals(List.of("a"), first.get(5, TimeUnit.SECONDS));
            assertTrue(store.ready("outbox", 10).isEmpty());
        } finally {
            release.countDown();
            running.shutdownNow();
        }
    }

    @Test
    void postgresSnapshotKeepsItsVersionWithoutBlockingTheSessionWriter() {
        assumeTrue(dialect == JdbcRecordStore.Dialect.POSTGRESQL);
        store.transaction(
                "scope",
                tx -> {
                    tx.put("", DurableJson.value("first"));
                    tx.put("part", DurableJson.value("first"));
                    return null;
                });
        var writer = Executors.newSingleThreadExecutor();
        try {
            store.snapshot(
                    "scope",
                    tx -> {
                        assertEquals("first", tx.get("").asText());
                        try {
                            writer.submit(
                                            () ->
                                                    store.transaction(
                                                            "scope",
                                                            write -> {
                                                                write.put(
                                                                        "",
                                                                        DurableJson.value(
                                                                                "second"));
                                                                write.put(
                                                                        "part",
                                                                        DurableJson.value(
                                                                                "second"));
                                                                return null;
                                                            }))
                                    .get(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new AssertionError("The reader held a Session write lock", e);
                        }
                        assertEquals("first", tx.get("part").asText());
                        return null;
                    });
        } finally {
            writer.shutdownNow();
        }
        String result = store.snapshot("scope", tx -> tx.get("part").asText());
        assertEquals("second", result);
    }

    @Test
    void postgresClockForFencingIsReadAfterTheRootLock() throws Exception {
        assumeTrue(dialect == JdbcRecordStore.Dialect.POSTGRESQL);
        store.transaction(
                "scope",
                tx -> {
                    tx.put("", DurableJson.value(true));
                    return null;
                });
        var writer = Executors.newSingleThreadExecutor();
        try (var locked = connections.open();
                var statement = locked.createStatement()) {
            locked.setAutoCommit(false);
            try (var row =
                    statement.executeQuery(
                            "SELECT payload FROM durable_records WHERE record_key='scope' FOR"
                                    + " UPDATE")) {
                assertTrue(row.next());
            }
            var entered = new CountDownLatch(1);
            var waiting =
                    writer.submit(
                            () -> {
                                entered.countDown();
                                return store.transaction("scope", RecordStore.Transaction::now);
                            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiting.get(200, TimeUnit.MILLISECONDS));
            long beforeUnlock;
            try (var row =
                    statement.executeQuery(
                            "SELECT CAST(EXTRACT(EPOCH FROM clock_timestamp())*1000 AS BIGINT)")) {
                row.next();
                beforeUnlock = row.getLong(1);
            }
            locked.commit();
            assertTrue(waiting.get(5, TimeUnit.SECONDS) >= beforeUnlock);
        } finally {
            writer.shutdownNow();
        }
    }

    @Test
    void prefixRangesAndPaginationUseTheSameByteOrder() {
        var expected = List.of("signal:%", "signal:A", "signal:a", "signal:🚀");
        for (var key : List.of("signal:a", "signal;after", "signal:🚀", "signal:A", "signal:%")) {
            store.transaction(
                    key,
                    tx -> {
                        tx.put("", DurableJson.value(true));
                        return null;
                    });
        }
        store.transaction(
                "scope",
                tx -> {
                    for (var key : expected) tx.put(key, DurableJson.value(true));
                    tx.put("signal;after", DurableJson.value(true));
                    assertEquals(expected, tx.keys("signal:", null, 10));
                    assertEquals(expected.subList(2, 4), tx.keys("signal:", "signal:A", 2));
                    return null;
                });
        assertEquals(expected, store.keys("signal:", null, 10));
        assertEquals(expected.subList(2, 4), store.keys("signal:", "signal:A", 2));
    }

    @Test
    void siblingsRetainIndependentPayloadsOrderingAndDeadlinesAfterReopen() {
        store.transaction(
                "session",
                tx -> {
                    tx.put("thread:a", DurableJson.value("queued"));
                    tx.put("thread:b", DurableJson.value("queued"));
                    tx.schedule("brain", "b", 2, DurableJson.value("second"));
                    tx.schedule("brain", "a", 1, DurableJson.value("first"));
                    tx.schedule("brain", "later", Long.MAX_VALUE, DurableJson.value("future"));
                    return null;
                });
        store.close();
        store = new JdbcRecordStore(connections, dialect, false);
        assertEquals(
                List.of(
                        new RecordStore.Work("session", "a", 1, DurableJson.value("first")),
                        new RecordStore.Work("session", "b", 2, DurableJson.value("second"))),
                store.ready("brain", 10));
        assertEquals(
                List.of("a"),
                store.ready("brain", 1).stream().map(RecordStore.Work::workId).toList());
    }

    @Test
    void rescheduleAndRemovalDoNotChangeSiblingsOtherScopesOrOtherQueues() {
        for (String scope : List.of("session-a", "session-b"))
            store.transaction(
                    scope,
                    tx -> {
                        tx.schedule("brain", "a", 1, DurableJson.value("original"));
                        tx.schedule("brain", "b", 1, DurableJson.value("sibling"));
                        tx.schedule("other", "a", 1, DurableJson.value("other"));
                        return null;
                    });
        store.transaction(
                "session-a",
                tx -> {
                    tx.schedule("brain", "a", 0, DurableJson.value("updated"));
                    tx.schedule("brain", "b", -1, null);
                    return null;
                });
        assertEquals(
                List.of(
                        new RecordStore.Work("session-a", "a", 0, DurableJson.value("updated")),
                        new RecordStore.Work("session-b", "a", 1, DurableJson.value("original")),
                        new RecordStore.Work("session-b", "b", 1, DurableJson.value("sibling"))),
                store.ready("brain", 10));
        assertEquals(2, store.ready("other", 10).size());
    }

    @Test
    void rollbackRestoresBothStateAndEveryWorkMutation() {
        store.transaction(
                "session",
                tx -> {
                    tx.put("", DurableJson.value("before"));
                    tx.schedule("brain", "a", 0, DurableJson.value("before"));
                    return null;
                });
        assertThrows(
                IllegalStateException.class,
                () ->
                        store.transaction(
                                "session",
                                tx -> {
                                    assertEquals("before", tx.get("").asText());
                                    tx.put("", DurableJson.value("after"));
                                    assertEquals("after", tx.get("").asText());
                                    tx.put("thread:b", DurableJson.value("queued"));
                                    assertEquals("queued", tx.get("thread:b").asText());
                                    assertEquals(List.of("thread:b"), tx.keys("thread:", null, 10));
                                    tx.put("thread:b", null);
                                    assertNull(tx.get("thread:b"));
                                    assertTrue(tx.parts("thread:", null, 10).isEmpty());
                                    tx.schedule("brain", "a", -1, null);
                                    tx.schedule("brain", "b", 0, DurableJson.value("new"));
                                    throw new IllegalStateException("abort before commit");
                                }));
        assertEquals(
                List.of(new RecordStore.Work("session", "a", 0, DurableJson.value("before"))),
                store.ready("brain", 10));
        store.transaction(
                "session",
                tx -> {
                    assertEquals("before", tx.get("").asText());
                    assertNull(tx.get("thread:b"));
                    return null;
                });
    }

    @Test
    void concurrentConnectionsCannotLoseAnotherThreadsWork() throws Exception {
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try (var other = new JdbcRecordStore(connections, dialect, false)) {
            var first = executor.submit(() -> writeAfter(start, store, "a"));
            var second = executor.submit(() -> writeAfter(start, other, "b"));
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(
                    List.of("a", "b"),
                    store.ready("brain", 10).stream().map(RecordStore.Work::workId).toList());
            store.transaction(
                    "session",
                    tx -> {
                        assertEquals("a", tx.get("thread:a").asText());
                        assertEquals("b", tx.get("thread:b").asText());
                        return null;
                    });
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private void writeAfter(CountDownLatch start, RecordStore records, String id) {
        try {
            if (!start.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Writer not released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        records.transaction(
                "session",
                tx -> {
                    tx.put("thread:" + id, DurableJson.value(id));
                    tx.schedule("brain", id, 0, DurableJson.value(id));
                    return null;
                });
    }

    @Test
    void incompatibleWorkSchemaIsRejectedWithoutConvertingOrErasingRows() throws Exception {
        store.close();
        try (var c = connections.open();
                var s = c.createStatement()) {
            s.execute("DROP TABLE durable_work");
            s.execute(
                    "CREATE TABLE durable_work(queue VARCHAR(256), record_key VARCHAR(512),"
                            + " ready_at BIGINT, payload TEXT, PRIMARY KEY(queue,record_key))");
            s.execute("INSERT INTO durable_work VALUES ('brain','preserve',0,'original')");
        }
        for (boolean initialize : List.of(false, true)) {
            var failure =
                    assertThrows(
                            DurableException.class,
                            () -> new JdbcRecordStore(connections, dialect, initialize));
            assertEquals(DurableException.Code.INCOMPATIBLE, failure.code());
        }
        try (var c = connections.open();
                var s = c.createStatement();
                var rows = s.executeQuery("SELECT record_key,payload FROM durable_work")) {
            assertTrue(rows.next());
            assertEquals("preserve", rows.getString(1));
            assertEquals("original", rows.getString(2));
            assertFalse(rows.next());
        }
    }

    @Test
    void previousSessionLayoutWithoutLifecycleHistoryIsRejectedWithoutChangingStoredData() {
        var key = new SessionKey("test", "old-projection");
        var specification = new SessionSpec(key, new ThreadBinding("agent", "v1", "v1"), null);
        var backend = new TransactionalSessionBackend(store);
        backend.create(specification);
        var previous =
                store.transaction(
                        key.storageKey(),
                        tx -> {
                            var value = (ObjectNode) tx.get("").deepCopy();
                            value.put("format", 10);
                            tx.put("", value);
                            tx.put("tool-view:old-execution", DurableJson.value("original"));
                            return value;
                        });
        assertEquals(
                DurableException.Code.INCOMPATIBLE,
                assertThrows(DurableException.class, () -> backend.snapshot(key)).code());
        assertEquals(
                DurableException.Code.INCOMPATIBLE,
                assertThrows(DurableException.class, () -> backend.create(specification)).code());
        store.transaction(
                key.storageKey(),
                tx -> {
                    assertEquals(previous, tx.get(""));
                    assertEquals(DurableJson.value("original"), tx.get("tool-view:old-execution"));
                    return null;
                });
    }

    @Test
    void invalidIdentityRollsBackTheTransactionBeforeAnyReadyItemIsPublished() {
        for (String workId : List.of("", " ", "x".repeat(513)))
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            store.transaction(
                                    "session",
                                    tx -> {
                                        tx.put("", DurableJson.value("uncommitted"));
                                        tx.schedule(
                                                "brain", workId, 0, DurableJson.value("invalid"));
                                        return null;
                                    }));
        assertTrue(store.ready("brain", 10).isEmpty());
        store.transaction(
                "session",
                tx -> {
                    assertNull(tx.get(""));
                    return null;
                });
    }
}
