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
package io.agentscope.extensions.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionEventPush;
import io.agentscope.extensions.durable.jdbc.PostgresBackend;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.PGConnection;
import org.postgresql.ds.PGSimpleDataSource;

class PostgresSessionSseTest {
    private static final int TIMEOUT = 15;
    private static final SessionKey KEY = new SessionKey("tenant", "push-session");
    private static final ThreadBinding BINDING = new ThreadBinding("demo", "v1", "v1");
    private static final ThreadKey MAIN = new ThreadKey(KEY, "main");
    private static final ThreadKey CHILD = new ThreadKey(KEY, "child");

    @Test
    @Timeout(90)
    void instancesFanOutInCommitOrderAndRepairTheLastEventWithoutAnotherCommit() throws Exception {
        String url = System.getProperty("durable.test.jdbcUrl");
        assumeTrue(url != null, "Run against PostgreSQL using durable.test.jdbcUrl");
        String schema = "durable_sse_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url);
                var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                exercise(url, schema, db);
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private void exercise(String url, String schema, Connection control) throws Exception {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        var writerData = source(url, schema, new CountingDataSource());
        var peerData = source(url, schema, new CountingDataSource());
        var readerA = source(url, schema, new CountingDataSource());
        var readerB = source(url, schema, new CountingDataSource());
        var listenA = source(url, schema, new ListenerDataSource());
        var listenB = source(url, schema, new ListenerDataSource());
        var omit = new AtomicBoolean();
        var dropped = new AtomicInteger();
        var tasks = Executors.newCachedThreadPool();
        try (var writer = postgres(writerData, writerData, key, true);
                var peer = postgres(peerData, peerData, key, false);
                var nodeA = postgres(readerA, listenA, key, false);
                var nodeB = postgres(readerB, listenB, key, false)) {
            writer.create(new SessionSpec(KEY, BINDING, null));
            writer.createThread(new ThreadSpec(CHILD, BINDING));
            var baseline = writer.events(KEY, null, 100);
            var childBaseline = writer.events(CHILD, null, 100);
            try (var readyA = ready(nodeA);
                    var readyB = ready(nodeB);
                    var apiA = new Api(tap(nodeA, new AtomicBoolean(), new AtomicInteger(), true));
                    var apiB = new Api(tap(nodeB, omit, dropped, false))) {
                var client = HttpClient.newHttpClient();
                try (var a1 = apiA.open(client, null, false);
                        var a2 = apiA.open(client, null, false);
                        var b1 = apiB.open(client, null, false);
                        var child = apiB.open(client, null, true)) {
                    assertEquals(baseline.events(), a1.read(tasks, baseline.events().size()));
                    assertEquals(baseline.events(), a2.read(tasks, baseline.events().size()));
                    assertEquals(baseline.events(), b1.read(tasks, baseline.events().size()));
                    assertEquals(
                            childBaseline.events(),
                            child.read(tasks, childBaseline.events().size()));
                    int readsA = readerA.borrows.get();
                    int readsB = readerB.borrows.get();

                    var go = new CountDownLatch(1);
                    var mainWrite =
                            tasks.submit(
                                    () -> {
                                        assertTrue(go.await(TIMEOUT, TimeUnit.SECONDS));
                                        return writer.submit(
                                                MAIN, "main-one", DurableJson.value("one"));
                                    });
                    var childWrite =
                            tasks.submit(
                                    () -> {
                                        assertTrue(go.await(TIMEOUT, TimeUnit.SECONDS));
                                        return peer.submit(
                                                CHILD, "child-one", DurableJson.value("two"));
                                    });
                    go.countDown();
                    mainWrite.get(TIMEOUT, TimeUnit.SECONDS);
                    childWrite.get(TIMEOUT, TimeUnit.SECONDS);
                    assertTrue(
                            writer.claim(MAIN, "fixture-brain", Duration.ofSeconds(30))
                                    .isPresent());
                    var first = writer.events(KEY, baseline.cursor(), 100);
                    assertTrue(
                            first.events().stream()
                                    .anyMatch(
                                            event ->
                                                    "session.activity_changed"
                                                            .equals(event.type())));

                    var firstChild = writer.events(CHILD, childBaseline.cursor(), 100);
                    assertTrue(first.events().size() >= 2);
                    assertEquals(first.events(), a1.read(tasks, first.events().size()));
                    assertEquals(first.events(), a2.read(tasks, first.events().size()));
                    assertEquals(first.events(), b1.read(tasks, first.events().size()));
                    assertEquals(
                            firstChild.events(), child.read(tasks, firstChild.events().size()));
                    Thread.sleep(
                            180); // Over several SSE idle intervals. No storage read on the good
                    // path.
                    assertEquals(readsA, readerA.borrows.get());
                    assertEquals(readsB, readerB.borrows.get());

                    // Node B misses the data frames of this last transaction, but receives its
                    // watermark.
                    omit.set(true);
                    peer.submit(CHILD, "missing-tail", DurableJson.value("three"));
                    var tail = writer.events(KEY, first.cursor(), 100);
                    var childTail = writer.events(CHILD, firstChild.cursor(), 100);
                    assertTrue(!tail.events().isEmpty());
                    assertEquals(tail.events(), a1.read(tasks, tail.events().size()));
                    assertEquals(tail.events(), a2.read(tasks, tail.events().size()));
                    assertEquals(tail.events(), b1.read(tasks, tail.events().size()));
                    assertEquals(childTail.events(), child.read(tasks, childTail.events().size()));
                    assertTrue(dropped.get() >= 1);
                    assertEquals(readsA, readerA.borrows.get());
                    assertTrue(readerB.borrows.get() > readsB);
                    omit.set(false);

                    // Now lose both data and watermark on B by removing its real LISTEN connection.
                    listenB.pause(control);
                    try {
                        peer.submit(MAIN, "while-listener-down", DurableJson.value("four"));
                    } finally {
                        listenB.resume();
                    }
                    var duringDisconnect = writer.events(KEY, tail.cursor(), 100);
                    assertEquals(
                            duringDisconnect.events(),
                            b1.read(tasks, duringDisconnect.events().size()));
                    assertEquals(
                            duringDisconnect.events(),
                            a1.read(tasks, duringDisconnect.events().size()));
                    assertEquals(
                            duringDisconnect.events(),
                            a2.read(tasks, duringDisconnect.events().size()));

                    // Reconnect the user's HTTP connection to the other API at the preceding
                    // cursor.
                    try (var resumed = apiB.open(client, tail.cursor(), false)) {
                        assertEquals(
                                duringDisconnect.events(),
                                resumed.read(tasks, duringDisconnect.events().size()));
                    }
                }
                var history = writer.events(KEY, null, 100).events();
                var first = history.get(0).cursor();
                var second = history.get(1).cursor();
                assertTrue(writer.eventsBefore(KEY, first, 10).events().isEmpty());
                writer.pruneEvents(KEY, first);
                assertEquals(
                        DurableException.Code.CURSOR_EXPIRED,
                        assertThrows(
                                        DurableException.class,
                                        () -> writer.eventsBefore(KEY, second, 10))
                                .code());
                assertEquals(second, writer.events(KEY, first, 1).cursor());
                writer.pruneEvents(KEY, writer.events(KEY, baseline.cursor(), 100).highWatermark());
                var fresh = writer.snapshot(KEY);
                assertEquals(fresh.cursor(), writer.events(KEY, fresh.cursor(), 100).cursor());
                assertEquals(
                        DurableException.Code.CURSOR_EXPIRED,
                        assertThrows(
                                        DurableException.class,
                                        () -> writer.events(KEY, baseline.cursor(), 100))
                                .code());
            }
        } finally {
            tasks.shutdownNow();
        }
    }

    private static SessionBackend postgres(
            PGSimpleDataSource data, PGSimpleDataSource listeners, byte[] key, boolean initialize) {
        return PostgresBackend.builder()
                .dataSource(data)
                .initializeSchema(initialize)
                .sessionEventPush(listeners, key)
                .build();
    }

    private static <T extends PGSimpleDataSource> T source(String url, String schema, T data) {
        data.setURL(url);
        data.setCurrentSchema(schema);
        return data;
    }

    private static AutoCloseable ready(SessionBackend backend) throws Exception {
        var open = new CountDownLatch(1);
        var subscription =
                backend.sessionEventPush(KEY)
                        .subscribe(
                                KEY,
                                update -> {
                                    if (update.repair()) open.countDown();
                                });
        if (!open.await(TIMEOUT, TimeUnit.SECONDS)) {
            subscription.close();
            throw new AssertionError("PostgreSQL listener did not become active");
        }
        return subscription;
    }

    private static SessionBackend tap(
            SessionBackend backend, AtomicBoolean omit, AtomicInteger dropped, boolean duplicate) {
        return (SessionBackend)
                Proxy.newProxyInstance(
                        SessionBackend.class.getClassLoader(),
                        new Class<?>[] {SessionBackend.class},
                        (proxy, method, args) -> {
                            if ("sessionEventPush".equals(method.getName())) {
                                var push = backend.sessionEventPush((SessionKey) args[0]);
                                return (SessionEventPush)
                                        (session, receiver) ->
                                                push.subscribe(
                                                        session,
                                                        update -> {
                                                            if (update.event() != null
                                                                    && omit.get()) {
                                                                dropped.incrementAndGet();
                                                                return;
                                                            }
                                                            receiver.accept(update);
                                                            if (update.event() != null && duplicate)
                                                                receiver.accept(update);
                                                        });
                            }
                            try {
                                return method.invoke(backend, args);
                            } catch (InvocationTargetException error) {
                                throw error.getCause();
                            }
                        });
    }

    private static class CountingDataSource extends PGSimpleDataSource {
        private final AtomicInteger borrows = new AtomicInteger();

        @Override
        public Connection getConnection() throws SQLException {
            borrows.incrementAndGet();
            return super.getConnection();
        }
    }

    private static final class ListenerDataSource extends PGSimpleDataSource {
        private volatile CountDownLatch paused = new CountDownLatch(0);
        private volatile int pid;

        @Override
        public Connection getConnection() throws SQLException {
            try {
                if (!paused.await(TIMEOUT, TimeUnit.SECONDS))
                    throw new SQLException("Landmark: listener not resumed");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new SQLException(failure);
            }
            var db = super.getConnection();
            pid = db.unwrap(PGConnection.class).getBackendPID();
            return db;
        }

        void pause(Connection control) throws SQLException {
            paused = new CountDownLatch(1);
            try (var query = control.prepareStatement("SELECT pg_terminate_backend(?)")) {
                query.setInt(1, pid);
                try (var result = query.executeQuery()) {
                    assertTrue(result.next() && result.getBoolean(1), "Expected active LISTEN PID");
                }
            }
        }

        void resume() {
            paused.countDown();
        }
    }

    private static final class Api implements AutoCloseable {
        private final DurableRuntime runtime;
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();

        Api(SessionBackend backend) throws IOException {
            runtime = DurableRuntime.builder().backend(backend).build();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext(
                    "/events",
                    new SessionEventHandler(
                            runtime,
                            (exchange, operation, namespace, session) -> {},
                            Duration.ofSeconds(60),
                            Duration.ofMillis(20)));
            server.start();
        }

        Stream open(HttpClient client, String cursor, boolean thread) throws Exception {
            var target =
                    URI.create(
                            "http://127.0.0.1:"
                                    + server.getAddress().getPort()
                                    + "/events?namespace="
                                    + KEY.namespace()
                                    + "&sessionId="
                                    + KEY.sessionId()
                                    + (thread ? "&threadId=child" : ""));
            var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(TIMEOUT));
            if (cursor != null) request.header("Last-Event-ID", cursor);
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            return new Stream(
                    new BufferedReader(
                            new InputStreamReader(response.body(), StandardCharsets.UTF_8)));
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
            runtime.close();
        }
    }

    private record Stream(BufferedReader reader) implements AutoCloseable {
        List<PublicEvent> read(ExecutorService tasks, int count) throws Exception {
            return tasks.submit(
                            () -> {
                                var events = new ArrayList<PublicEvent>();
                                boolean committed = false;
                                while (events.size() < count) {
                                    String line = reader.readLine();
                                    assertNotNull(line, "SSE closed before expected event");
                                    if (line.startsWith("event: "))
                                        committed = "event: durable".equals(line);
                                    if (committed && line.startsWith("data: ")) {
                                        events.add(
                                                DurableJson.convert(
                                                        DurableJson.parse(line.substring(6)),
                                                        PublicEvent.class));
                                        committed = false;
                                    }
                                }
                                return List.copyOf(events);
                            })
                    .get(TIMEOUT, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            reader.close();
        }
    }
}
