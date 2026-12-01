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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionStreamEvent.Committed;
import io.agentscope.durable.SessionStreamEvent.SnapshotReset;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGConnectionPoolDataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** Complete adapters use the same application API, locally and on a real PostgreSQL server. */
class BackendAssemblyTest {
    @TempDir Path directory;
    final SessionKey session = new SessionKey("application", "session");
    final String postgresUrl = System.getProperty("durable.test.jdbcUrl");
    String schema;
    PGSimpleDataSource dataSource;
    SessionBackend backend;

    @BeforeEach
    void setup() throws Exception {
        if (postgresUrl != null) {
            schema = "durable_assembly_" + UUID.randomUUID().toString().replace("-", "");
            try (var connection = DriverManager.getConnection(postgresUrl);
                    var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA " + schema);
            }
            dataSource = new PGSimpleDataSource();
            dataSource.setUrl(postgresUrl);
            dataSource.setCurrentSchema(schema);
            // Real connections with a pool-like manual-commit default exercise DDL persistence.
            var initializer = mock(DataSource.class);
            when(initializer.getConnection())
                    .thenAnswer(
                            invocation -> {
                                var connection = dataSource.getConnection();
                                connection.setAutoCommit(false);
                                return connection;
                            });
            PostgresBackend.initializeSchema(initializer);
        }
        backend = open();
        backend.create(
                new SessionSpec(
                        session, new ThreadBinding("fixture", "v1", "1"), DurableJson.value(null)));
    }

    SessionBackend open() {
        return dataSource == null
                ? LocalBackend.open(directory.resolve("nested/data"))
                : PostgresBackend.builder().dataSource(dataSource).build();
    }

    DurableRuntime runtime() {
        return DurableRuntime.builder()
                .backend(backend)
                .pollInterval(Duration.ofMillis(20))
                .build();
    }

    @AfterEach
    void cleanup() throws Exception {
        if (backend != null) backend.close();
        if (schema != null)
            try (var connection = DriverManager.getConnection(postgresUrl);
                    var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
    }

    @Test
    void snapshotDoesNotMakeTheNextPooledBorrowReadOnly() throws Exception {
        assumeTrue(dataSource != null);
        var pool = new PGConnectionPoolDataSource();
        pool.setUrl(postgresUrl);
        pool.setCurrentSchema(schema);
        var physical = pool.getPooledConnection();
        try {
            var source = mock(DataSource.class);
            when(source.getConnection()).thenAnswer(call -> physical.getConnection());
            try (var pooled = PostgresBackend.builder().dataSource(source).build()) {
                assertTrue(pooled.snapshot(session).turns().isEmpty());
                var second = new SessionKey("application", "next");
                pooled.create(
                        new SessionSpec(
                                second,
                                new ThreadBinding("fixture", "v1", "1"),
                                DurableJson.value(null)));
                assertTrue(pooled.snapshot(second).turns().isEmpty());
            }
        } finally {
            physical.close();
        }
    }

    @Test
    void localBackendsReopenAndCannotShadowEachOther() {
        var sqlite = directory.resolve("explicit-sqlite");
        try (var first = LocalBackend.open(sqlite)) {
            first.create(
                    new SessionSpec(
                            session,
                            new ThreadBinding("fixture", "v1", "1"),
                            DurableJson.value(null)));
        }
        try (var reopened = LocalBackend.open(sqlite)) {
            assertTrue(reopened.snapshot(session).turns().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> LocalBackend.file(sqlite));
            assertFalse(Files.exists(sqlite.resolve("records")));
        }
        var files = directory.resolve("only-files");
        try (var local = LocalBackend.file(files)) {
            assertThrows(IllegalArgumentException.class, () -> LocalBackend.open(files));
            assertFalse(Files.exists(files.resolve("durable.db")));
            local.create(
                    new SessionSpec(
                            session,
                            new ThreadBinding("fixture", "v1", "1"),
                            DurableJson.value(null)));
        }
        try (var reopened = LocalBackend.file(files)) {
            assertTrue(reopened.snapshot(session).turns().isEmpty());
        }
    }

    @Test
    void immutableFilePublicationReusesAndVerifiesTheExistingDestination() throws Exception {
        var root = directory.resolve("objects");
        var writer = new FileObjectStore(root);
        var reopened = new FileObjectStore(root);
        byte[] content = {1, 2, 3};
        String scope = ObjectStore.digest(content);
        var ref = writer.put(scope, content);
        assertArrayEquals(content, reopened.read(ref));
        assertEquals(ref, reopened.put(scope, content));
        byte[] damaged = {3, 2, 1};
        Files.write(root.resolve(ref.key()), damaged);
        assertEquals(
                DurableException.Code.INVALID,
                assertThrows(DurableException.class, () -> writer.put(scope, content)).code());
        assertArrayEquals(damaged, Files.readAllBytes(root.resolve(ref.key())));
    }

    @Test
    void completeBackendReopensOriginalAdmissionAndClosesOnlyItsOwnStore() throws Exception {
        var notifications = new AtomicInteger();
        var other = open();
        try (other;
                var subscription =
                        backend.wakeups().subscribe(key -> notifications.incrementAndGet())) {
            var receipt =
                    backend.submit(
                            new ThreadKey(session, "main"), "request", DurableJson.value("hello"));
            assertEquals(1, notifications.get());
            assertTrue(backend.capabilities().durable());
            assertEquals(dataSource != null, backend.capabilities().sharedAcrossHosts());
            backend.close();
            backend.close();
            assertThrows(IllegalStateException.class, () -> backend.snapshot(session));
            assertEquals(
                    receipt,
                    other.admission(new ThreadKey(session, "main"), "request").orElseThrow());
            backend = open();
            assertEquals(
                    receipt,
                    backend.submit(
                            new ThreadKey(session, "main"), "request", DurableJson.value("hello")));
            if (dataSource == null)
                assertTrue(Files.isRegularFile(directory.resolve("nested/data/durable.db")));
        }
    }

    @Test
    void managedObserverBootstrapsRetriesCallbackAndResumesFromAcknowledgedCursor()
            throws Exception {
        backend.submit(new ThreadKey(session, "main"), "before", DurableJson.value("input"));
        var snapshotReady = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var errors = new AtomicInteger();
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .pollInterval(Duration.ofMillis(20))
                        .onError(
                                (key, error) -> {
                                    errors.incrementAndGet();
                                    throw new IllegalStateException("Reporter failed");
                                })
                        .build()) {
            String cursor;
            try (var observer =
                    runtime.getSession(session)
                            .subscribeEvents(
                                    EventStreamOptions.builder().fromSnapshot().build(),
                                    event -> {
                                        if (event instanceof SnapshotReset reset) {
                                            assertEquals(1, reset.snapshot().turns().size());
                                            snapshotReady.countDown();
                                            return;
                                        }
                                        if (calls.incrementAndGet() == 1)
                                            throw new DurableException(
                                                    DurableException.Code.CURSOR_EXPIRED,
                                                    "Business callback failure");
                                        delivered.countDown();
                                    })) {
                assertTrue(snapshotReady.await(5, TimeUnit.SECONDS));
                runtime.getSession(session).submit("after", "input");
                assertTrue(delivered.await(5, TimeUnit.SECONDS));
                // cursor is set after the callback returns; wait for that acknowledgement.
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                String expected = runtime.getSession(session).snapshot().cursor();
                while (!expected.equals(observer.cursor()) && System.nanoTime() < until)
                    Thread.sleep(1);
                cursor = observer.cursor();
                assertEquals(expected, cursor);
                assertEquals(3, calls.get()); // Queued + input message, with one callback retry.
                assertEquals(1, errors.get());
            }
            var resumed = new CountDownLatch(1);
            var third = runtime.getSession(session).submit("third", "input");
            try (var observer =
                    runtime.getSession(session)
                            .subscribeEvents(
                                    EventStreamOptions.builder().after(cursor).build(),
                                    event -> {
                                        if (!(event instanceof Committed committed))
                                            throw new AssertionError("Unexpected snapshot");
                                        assertEquals(third.turnId(), committed.event().turnId());
                                        resumed.countDown();
                                    })) {
                assertTrue(resumed.await(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void missedHintsAndFailedSnapshotCallbackRecoverWithoutCallerPolling() throws Exception {
        backend = backend.withWakeups(Wakeups.none());
        backend.submit(new ThreadKey(session, "main"), "one", DurableJson.value("input"));
        String old = backend.snapshot(session).cursor();
        backend.submit(new ThreadKey(session, "main"), "two", DurableJson.value("input"));
        backend.pruneEvents(session, backend.snapshot(session).cursor());
        var resets = new AtomicInteger();
        var reset = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        try (var runtime = runtime();
                var observer =
                        runtime.getSession(session)
                                .subscribeEvents(
                                        EventStreamOptions.builder().after(old).build(),
                                        event -> {
                                            if (event instanceof SnapshotReset snapshot) {
                                                if (resets.incrementAndGet() == 1)
                                                    throw new IllegalStateException(
                                                            "Projection unavailable");
                                                assertEquals(2, snapshot.snapshot().turns().size());
                                                reset.countDown();
                                            } else delivered.countDown();
                                        })) {
            assertTrue(reset.await(5, TimeUnit.SECONDS));
            runtime.getSession(session).submit("three", "input");
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertEquals(2, resets.get());
        }
    }

    @Test
    void closingObserversDetachesIndependentlyAndRuntimeClosesRemainingSubscriptions()
            throws Exception {
        var local = Wakeups.local();
        var active = new AtomicInteger();
        backend =
                backend.withWakeups(
                        new Wakeups() {
                            public void publish(SessionKey key) {
                                local.publish(key);
                            }

                            public AutoCloseable subscribe(Consumer<SessionKey> listener) {
                                active.incrementAndGet();
                                var registered = local.subscribe(listener);
                                return () -> {
                                    registered.close();
                                    active.decrementAndGet();
                                };
                            }
                        });
        var snapshots = new CountDownLatch(2);
        var delivered = new CountDownLatch(1);
        var firstCalls = new AtomicInteger();
        try (var runtime = runtime();
                var first =
                        runtime.getSession(session)
                                .subscribeEvents(
                                        EventStreamOptions.builder().fromSnapshot().build(),
                                        e -> {
                                            if (e instanceof SnapshotReset) snapshots.countDown();
                                            else firstCalls.incrementAndGet();
                                        });
                var second =
                        runtime.getSession(session)
                                .subscribeEvents(
                                        EventStreamOptions.builder().fromSnapshot().build(),
                                        e -> {
                                            if (e instanceof SnapshotReset) snapshots.countDown();
                                            else delivered.countDown();
                                        })) {
            assertTrue(snapshots.await(5, TimeUnit.SECONDS));
            first.close();
            first.close();
            assertEquals(1, active.get());
            var turn = runtime.getSession(session).submit("request", "input");
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertEquals(0, firstCalls.get());
            runtime.close();
            assertTrue(second.isClosed());
            assertEquals(0, active.get());
            assertFalse(
                    backend.turn(new ThreadKey(session, "main"), turn.turnId())
                            .cancellationRequested());
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            runtime.getSession(session)
                                    .subscribeEvents(EventStreamOptions.defaults(), e -> {}));
            assertEquals(1, backend.snapshot(session).turns().size());
        }
    }

    @Test
    void slowCallbackKeepsSerialOrderWhileHintsAreCoalesced() throws Exception {
        var initialized = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(6);
        var seen = new CopyOnWriteArrayList<String>();
        try (var runtime = runtime();
                var observer =
                        runtime.getSession(session)
                                .subscribeEvents(
                                        EventStreamOptions.builder().fromSnapshot().build(),
                                        event -> {
                                            if (!(event instanceof Committed committed)) {
                                                initialized.countDown();
                                                return;
                                            }
                                            seen.add(committed.event().turnId());
                                            if (seen.size() == 1) {
                                                entered.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException error) {
                                                    throw new IllegalStateException(error);
                                                }
                                            }
                                            completed.countDown();
                                        })) {
            assertTrue(initialized.await(5, TimeUnit.SECONDS));
            var one = runtime.getSession(session).submit("one", "input");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var two = runtime.getSession(session).submit("two", "input");
            var three = runtime.getSession(session).submit("three", "input");
            for (int i = 0; i < 100; i++) backend.wakeups().publish(session);
            assertEquals(List.of(one.turnId()), seen);
            release.countDown();
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(
                    List.of(
                            one.turnId(),
                            one.turnId(),
                            two.turnId(),
                            two.turnId(),
                            three.turnId(),
                            three.turnId()),
                    seen);
        } finally {
            release.countDown();
        }
    }
}
