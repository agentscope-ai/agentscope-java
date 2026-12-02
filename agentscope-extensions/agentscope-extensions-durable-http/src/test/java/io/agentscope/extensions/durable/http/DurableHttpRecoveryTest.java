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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class DurableHttpRecoveryTest {
    private static final Duration POLL = Duration.ofMillis(10);
    private static final long AWAIT_DEADLINE_SECONDS = 30;

    @TempDir Path directory;
    private final String postgresUrl = System.getProperty("durable.test.jdbcUrl");
    private final Map<Path, String> schemas = new HashMap<>();

    private JdbcRecordStore open(Path file) {
        if (postgresUrl == null) return JdbcRecordStore.sqlite(file);
        var schema =
                schemas.computeIfAbsent(
                        file,
                        ignored -> {
                            String name =
                                    "durable_http_recovery_"
                                            + UUID.randomUUID().toString().replace("-", "");
                            try (var connection = DriverManager.getConnection(postgresUrl);
                                    var statement = connection.createStatement()) {
                                statement.execute("CREATE SCHEMA " + name);
                            } catch (Exception error) {
                                throw new IllegalStateException(error);
                            }
                            return name;
                        });
        var properties = new Properties();
        properties.setProperty("currentSchema", schema);
        return JdbcRecordStore.postgres(postgresUrl, properties);
    }

    @AfterEach
    void cleanupSchemas() throws Exception {
        if (postgresUrl != null)
            try (var connection = DriverManager.getConnection(postgresUrl);
                    var statement = connection.createStatement()) {
                for (var schema : schemas.values())
                    statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
    }

    @Test
    void durableMailboxConfirmsExecutionAndCancellationWithoutAConnectedWorker() throws Exception {
        var execute = request("mailbox", "execute", "x");
        var cancel = request("mailbox", "cancel", "x");
        try (var records = open(directory.resolve("confirmed.db"));
                var executor = new SseHandsExecutor(POLL, Duration.ofMinutes(1), POLL, POLL)) {
            var backend = new TransactionalSessionBackend(records);
            executor.bind("hands", backend, LiveEvents.none());
            executor.startExecution(execute);
            executor.cancel(cancel, null);
            executor.open();
            var mailbox = new HandsMailbox(records, "hands", Duration.ofMinutes(1));
            var seen = new ArrayList<String>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_DEADLINE_SECONDS);
            while (seen.size() < 2 && System.nanoTime() < deadline) {
                var delivery = mailbox.claim();
                if (delivery == null) {
                    Thread.sleep(POLL.toMillis());
                } else {
                    var message = delivery.message();
                    seen.add(message.id());
                    assertTrue(
                            mailbox.acknowledge(
                                    new HandsMailbox.Receipt(
                                            message.id(), delivery.token(), message.session())));
                }
            }
            assertTrue(seen.contains(ExecutionMessages.batch(List.of(execute)).batchId()));
            assertTrue(seen.contains(ExecutionMessages.command(Kind.CANCEL, cancel).commandId()));
            // Let both publication leases expire without sending any Hands update.
            Thread.sleep(4 * POLL.toMillis());
            executor.close();
            var retries = new ArrayList<String>();
            var replacement =
                    new QueuedExecutor(
                            "hands",
                            records,
                            backend,
                            publication -> retries.add(publication.batch().batchId()),
                            control -> retries.add(control.commandId()),
                            POLL,
                            POLL,
                            LiveEvents.none());
            replacement.tick(Assertions::fail);
            assertTrue(retries.isEmpty());
            assertNull(mailbox.claim());
        }
    }

    private static ExecutionRequest request(String session, String id, String data) {
        return new ExecutionRequest(
                id,
                new ThreadKey(new SessionKey("tenant", session), "main"),
                "turn",
                new ToolCall(
                                "call-" + id,
                                "hands",
                                "echo",
                                DurableJson.value(Map.of("value", data)))
                        .withOrigin(new RunStepRef("run", "step")));
    }

    @Test
    void splitOversizedBatchAndRejectUndeliverableSingleBeforeStaging() {
        var data = "界".repeat(3 * 1024 * 1024);
        var first = request("batch", "first", data);
        var second = request("batch", "second", data);
        var batch = List.of(first, second);
        try (var records = open(directory.resolve("payload.db"));
                var executor = new SseHandsExecutor()) {
            executor.bind("hands", new TransactionalSessionBackend(records), LiveEvents.none());
            var mailbox = new HandsMailbox(records, "hands", Duration.ofMinutes(1));
            // Replay an already staged logical batch twice, as after loss of the publisher.
            var logical = new HandsMailbox.Message(ExecutionMessages.batch(batch), null);
            mailbox.publish(logical);
            mailbox.publish(logical);
            var seen = new ArrayList<String>();
            for (int i = 0; i < 2; i++) {
                var delivery = mailbox.claim();
                assertEquals(1, delivery.message().batch().requests().size());
                seen.add(delivery.message().batch().requests().get(0).executionId());
            }
            assertTrue(seen.containsAll(List.of("first", "second")));
            var impossible = request("batch", "impossible", data + data);
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(
                                    DurableException.class,
                                    () -> executor.dispatchBatch(null, List.of(first, impossible)))
                            .code());
            assertEquals(ExecutionState.NOT_FOUND, executor.query(first, null).state());
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> executor.startExecution(impossible))
                            .code());
            assertEquals(ExecutionState.NOT_FOUND, executor.query(impossible, null).state());
        }
    }

    @Test
    void failedPostsLeaveRoomForAnotherSessionAndRemainRetryable() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var root = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var healthyPosted = new CountDownLatch(1);
        var retried = new CountDownLatch(1);
        var recover = new AtomicBoolean();
        try (var records = open(directory.resolve("failed-posts.db"));
                var worker =
                        SseHandsWorker.builder(root, "hands", records, ignored -> null)
                                .pollInterval(POLL)
                                .onError(ignored -> {})
                                .build()) {
            var ledger = new TransactionalExecutionStore(records, "hands", ignored -> {});
            for (int i = 0; i < 33; i++) {
                var r = request("session-" + i, "id-" + i, "small");
                ledger.admit(r);
                ledger.denyStart(
                        ledger.claim(r, "owner", Duration.ofMinutes(1)).orElseThrow(), "denied");
            }
            var lastKey = ledger.pendingPublications(33).get(32);
            var healthy = ledger.pendingEvents(lastKey, 1).get(0).request().executionId();
            server.createContext(
                    "/events",
                    exchange -> {
                        try (exchange) {
                            var event =
                                    DurableJson.parse(
                                            new String(
                                                    exchange.getRequestBody().readAllBytes(),
                                                    StandardCharsets.UTF_8));
                            boolean last =
                                    healthy.equals(event.at("/request/executionId").asText());
                            if (!last && !recover.get()) {
                                exchange.sendResponseHeaders(403, -1);
                                return;
                            }
                            byte[] ok =
                                    DurableJson.value(
                                                    Map.of(
                                                            "version",
                                                            DurableHttp.VERSION,
                                                            "result",
                                                            true))
                                            .toString()
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, ok.length);
                            exchange.getResponseBody().write(ok);
                            if (last) healthyPosted.countDown();
                            else retried.countDown();
                        }
                    });
            server.start();
            worker.start();
            assertTrue(healthyPosted.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS));
            recover.set(true);
            assertTrue(retried.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS));
        } finally {
            server.stop(0);
        }
    }

    private static AgentScopeAdapter echoAdapter() {
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("offline-restart");
        when(model.stream(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            List<Msg> messages = invocation.getArgument(0);
                            var result =
                                    messages.stream()
                                            .flatMap(
                                                    m ->
                                                            m
                                                                    .getContentBlocks(
                                                                            ToolResultBlock.class)
                                                                    .stream())
                                            .filter(block -> !block.isSuspended())
                                            .findFirst();
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    result.isPresent()
                                                            ? List.of(
                                                                    result.get().getOutput().get(0))
                                                            : List.of(
                                                                    ToolUseBlock.builder()
                                                                            .id("call")
                                                                            .name("echo")
                                                                            .input(
                                                                                    Map.of(
                                                                                            "value",
                                                                                            "hands"
                                                                                                + " reply"))
                                                                            .build()))
                                            .build());
                        });
        return AgentScopeAdapter.forReAct(
                binding -> {
                    var toolkit = new Toolkit();
                    toolkit.registerSchema(
                            ToolSchema.builder()
                                    .name("echo")
                                    .description("Echo the input")
                                    .parameters(
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "properties",
                                                    Map.of("value", Map.of("type", "string"))))
                                    .build());
                    return ReActAgent.builder()
                            .name("agent")
                            .model(model)
                            .toolkit(toolkit)
                            .permissionContext(
                                    PermissionContextState.builder()
                                            .mode(PermissionMode.BYPASS)
                                            .build());
                },
                Map.of("echo", "hands"));
    }

    @Test
    void outboundWorkerCatchesUpAfterLateConnectionAndLostReceipt() throws Exception {
        var available = new CountDownLatch(2);
        var finish = new CountDownLatch(1);
        var replayed = new CountDownLatch(1);
        var dropReceipt = new AtomicBoolean(true);
        var dropEvent = new AtomicBoolean(true);
        var streams = new AtomicInteger();
        var lostReceipt = new AtomicReference<String>();
        var started = new CopyOnWriteArrayList<SessionKey>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(true, false, false));
        when(provider.startExecution(any()))
                .thenAnswer(
                        invocation -> {
                            ExecutionRequest request = invocation.getArgument(0);
                            started.add(request.session());
                            available.countDown();
                            assertTrue(finish.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS));
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    null,
                                    DurableJson.value(request.session().sessionId()),
                                    null);
                        });
        var database = directory.resolve("sse-brain.db");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var httpThreads = Executors.newCachedThreadPool();
        server.setExecutor(httpThreads);
        var executor =
                new SseHandsExecutor(
                        POLL, Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofSeconds(5));
        var peer =
                new SseHandsExecutor(
                        POLL, Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofSeconds(5));
        var http = HttpClient.newHttpClient();
        String key = "fixture-token";
        var root = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hands/");
        try (var brain = open(database);
                var replica = open(database);
                var hands = open(directory.resolve("sse-hands.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(new TransactionalSessionBackend(brain))
                                .harness("agent", "v1", echoAdapter())
                                .executor("hands", executor)
                                .pollInterval(POLL)
                                .build();
                var peerRuntime =
                        DurableRuntime.builder()
                                .backend(new TransactionalSessionBackend(replica))
                                .executor("hands", peer)
                                .build();
                var worker =
                        SseHandsWorker.builder(root, "hands", hands, request -> provider)
                                .transport(http, request -> request.header("X-Test-Key", key))
                                .pollInterval(POLL)
                                .parallelism(2, 2)
                                .onError(failures::add)
                                .build()) {
            SessionBackendHandler.Authorizer auth =
                    (exchange, operation, session) -> {
                        if (!key.equals(exchange.getRequestHeaders().getFirst("X-Test-Key")))
                            throw new SecurityException("Invalid test identity");
                        if (session != null && !session.namespace().equals("tenant"))
                            throw new SecurityException("Wrong namespace");
                    };
            var first = executor.handler(auth);
            var replacement = peer.handler(auth);
            server.createContext(
                    "/hands/",
                    exchange -> {
                        String path = exchange.getRequestURI().getPath();
                        boolean trusted =
                                key.equals(exchange.getRequestHeaders().getFirst("X-Test-Key"));
                        if (trusted && path.endsWith("/commands/stream")) streams.incrementAndGet();
                        if (trusted && path.endsWith("/receipts")) {
                            byte[] bytes = exchange.getRequestBody().readAllBytes();
                            String id =
                                    DurableJson.parse(new String(bytes, StandardCharsets.UTF_8))
                                            .path("id")
                                            .asText();
                            if (dropReceipt.compareAndSet(true, false)) {
                                lostReceipt.set(id);
                                try (exchange) {
                                    exchange.sendResponseHeaders(503, -1);
                                }
                                return;
                            }
                            exchange.setStreams(new ByteArrayInputStream(bytes), null);
                            replacement.handle(exchange);
                            if (id.equals(lostReceipt.get())) replayed.countDown();
                            return;
                        }
                        if (trusted
                                && path.endsWith("/events")
                                && dropEvent.compareAndSet(true, false)) {
                            try (exchange) {
                                exchange.sendResponseHeaders(503, -1);
                            }
                            return;
                        }
                        (dropReceipt.get() ? first : replacement).handle(exchange);
                    });
            server.start();
            assertEquals(
                    403,
                    http.send(
                                    HttpRequest.newBuilder(root.resolve("commands/stream")).build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode());
            runtime.start();
            var alpha = new SessionKey("tenant", "alpha");
            var beta = new SessionKey("tenant", "beta");
            var left = runtime.createSession(alpha, "agent").submit("request", "Use echo");
            var right = runtime.createSession(beta, "agent").submit("request", "Use echo");

            // Both dispatches must be discoverable in the shared mailbox before any Worker
            // connects.
            String mailbox = "durable-hands-sse:v1:" + DurableJson.hash("hands");
            long queuedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_DEADLINE_SECONDS);
            while (brain.ready(mailbox, 2).size() < 2 && System.nanoTime() < queuedBy)
                Thread.sleep(POLL.toMillis());
            assertEquals(2, brain.ready(mailbox, 2).size());
            assertEquals(0, streams.get());
            assertTrue(started.isEmpty());

            worker.start();
            assertTrue(
                    available.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS),
                    () -> failures.toString());
            assertTrue(
                    replayed.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS),
                    () -> failures.toString());
            assertTrue(streams.get() >= 2);
            assertFalse(left.status().status().terminal());
            assertFalse(right.status().status().terminal());
            finish.countDown();
            var deadline = Duration.ofSeconds(AWAIT_DEADLINE_SECONDS);
            var leftResult = left.await(deadline).toCompletableFuture().get(35, TimeUnit.SECONDS);
            var rightResult = right.await(deadline).toCompletableFuture().get(35, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, leftResult.status(), leftResult.error());
            assertEquals(TurnStatus.SUCCEEDED, rightResult.status(), rightResult.error());
            assertEquals("alpha", leftResult.output().path("content").get(0).path("text").asText());
            assertEquals("beta", rightResult.output().path("content").get(0).path("text").asText());
            assertEquals(2, started.size(), started::toString);
            assertTrue(started.containsAll(List.of(alpha, beta)));
            assertFalse(dropEvent.get());
            assertEquals(
                    1,
                    peerRuntime.getSession(alpha).listEvents(null, 100).events().stream()
                            .filter(event -> event.type().equals("turn.succeeded"))
                            .count());
        } finally {
            finish.countDown();
            server.stop(0);
            httpThreads.shutdownNow();
            assertTrue(httpThreads.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void apiRestartPreservesAnActiveTurnAndSseResumesFromItsCommittedCursor() throws Exception {
        var enteredHands = new CountDownLatch(1);
        var finishTool = new CountDownLatch(1);
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(true, false, false));
        when(provider.startExecution(any()))
                .thenAnswer(
                        invocation -> {
                            ExecutionRequest execution = invocation.getArgument(0);
                            enteredHands.countDown();
                            assertTrue(
                                    finishTool.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS),
                                    "API replacement did not release the tool");
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    null,
                                    execution.call().arguments().path("value"),
                                    null);
                        });
        var adapter = echoAdapter();
        var session = new SessionKey("tenant", "session");
        var database = directory.resolve("brain.db");
        var http = HttpClient.newHttpClient();
        var errors = new CopyOnWriteArrayList<Throwable>();
        try (var brain = open(database);
                var hands = open(directory.resolve("hands.db"))) {
            var backend = new TransactionalSessionBackend(brain);
            var ledger = new TransactionalExecutionStore(hands, "hands");
            var executor =
                    new QueuedExecutor(
                            "hands",
                            brain,
                            backend,
                            publication ->
                                    publication
                                            .batch()
                                            .requests()
                                            .forEach(
                                                    call ->
                                                            ledger.receive(
                                                                    ExecutionMessages.command(
                                                                            Kind.EXECUTE, call))),
                            ledger::receive,
                            POLL,
                            POLL,
                            LiveEvents.none());
            var transport = Executors.newSingleThreadScheduledExecutor();
            try (var worker =
                            WorkerRuntime.builder()
                                    .executionStore(ledger)
                                    .executor("hands", provider)
                                    .pollInterval(POLL)
                                    .onError(errors::add)
                                    .build();
                    var runtime =
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness("agent", "v1", adapter)
                                    .executor("hands", executor)
                                    .pollInterval(POLL)
                                    .build()) {
                // An in-process transport pumps the same persisted commands and events as a broker.
                transport.scheduleWithFixedDelay(
                        () -> {
                            executor.tick(errors::add);
                            try {
                                for (var key : ledger.pendingPublications(100)) {
                                    var events = ledger.pendingEvents(key, 100);
                                    events.forEach(executor::receive);
                                    ledger.published(events);
                                }
                            } catch (RuntimeException error) {
                                errors.add(error);
                            }
                        },
                        0,
                        POLL.toMillis(),
                        TimeUnit.MILLISECONDS);
                worker.start();
                runtime.start();
                String turnId;
                List<PublicEvent> beforeRestart;
                try (var store = open(database);
                        var api = AcceptanceApi.start(store)) {
                    var turn =
                            api.client()
                                    .createSession(session, "agent")
                                    .submit("request", "Use echo");
                    turnId = turn.turnId();
                    assertTrue(
                            enteredHands.await(AWAIT_DEADLINE_SECONDS, TimeUnit.SECONDS),
                            () -> "Hands did not start: " + errors);
                    beforeRestart = api.replay(http, null);
                    assertTrue(
                            beforeRestart.stream()
                                    .anyMatch(event -> event.type().equals("tool.requested")));
                    assertFalse(turn.status().status().terminal());
                }

                try (var store = open(database);
                        var api = AcceptanceApi.start(store)) {
                    var restored = api.client().getSession(session);
                    var turn = restored.submit("request", "Use echo");
                    assertEquals(turnId, turn.turnId());
                    assertFalse(turn.status().status().terminal());
                    assertFalse(turn.status().cancellationRequested());
                    finishTool.countDown();
                    var settled =
                            turn.await(Duration.ofSeconds(AWAIT_DEADLINE_SECONDS))
                                    .toCompletableFuture()
                                    .get(AWAIT_DEADLINE_SECONDS + 5, TimeUnit.SECONDS);
                    assertEquals(TurnStatus.SUCCEEDED, settled.status(), settled.error());
                    assertEquals(
                            "hands reply",
                            settled.output().path("content").get(0).path("text").asText());
                    var resumed =
                            api.replay(http, beforeRestart.get(beforeRestart.size() - 1).cursor());
                    assertTrue(
                            resumed.stream()
                                    .anyMatch(event -> event.type().equals("turn.succeeded")));
                    var replayed = new ArrayList<>(beforeRestart);
                    replayed.addAll(resumed);
                    assertEquals(restored.listEvents(null, 100).events(), replayed);
                    assertEquals(
                            1,
                            replayed.stream()
                                    .filter(event -> event.type().equals("turn.queued"))
                                    .count());
                    assertEquals(
                            1,
                            restored.history(null, 100).items().stream()
                                    .filter(
                                            item ->
                                                    item.path("requestId")
                                                            .asText()
                                                            .equals("request"))
                                    .count());
                    verify(provider, times(1)).startExecution(any());
                    assertTrue(errors.isEmpty(), () -> "Tool transport errors: " + errors);
                }
            } finally {
                transport.shutdownNow();
                assertTrue(transport.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    private record AcceptanceApi(
            HttpServer server, ExecutorService requests, DurableRuntime host, DurableRuntime client)
            implements AutoCloseable {
        static AcceptanceApi start(JdbcRecordStore store) throws IOException {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var host =
                    DurableRuntime.builder()
                            .backend(new TransactionalSessionBackend(store))
                            .definition("agent", "v1", AgentScopeCheckpointCodec.STATE_VERSION)
                            .build();
            var requests = Executors.newCachedThreadPool();
            DurableRuntimeHandler.Authorizer authorizer =
                    (exchange, operation, namespace, session) -> {};
            server.createContext("/api", new DurableRuntimeHandler(host, authorizer));
            server.createContext(
                    "/events",
                    new SessionEventHandler(host, authorizer, Duration.ofSeconds(1), POLL));
            server.setExecutor(requests);
            server.start();
            var client =
                    DurableRuntime.builder()
                            .transport(new DurableHttp(base(server).resolve("/api")))
                            .pollInterval(POLL)
                            .build();
            return new AcceptanceApi(server, requests, host, client);
        }

        List<PublicEvent> replay(HttpClient http, String cursor) throws Exception {
            var request =
                    HttpRequest.newBuilder(
                                    base(server)
                                            .resolve("/events?namespace=tenant&sessionId=session"))
                            .timeout(Duration.ofSeconds(10));
            if (cursor != null) request.header("Last-Event-ID", cursor);
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            var events =
                    response.body()
                            .lines()
                            .filter(line -> line.startsWith("data: "))
                            .map(
                                    line ->
                                            DurableJson.convert(
                                                    DurableJson.parse(
                                                            line.substring("data: ".length())),
                                                    PublicEvent.class))
                            .toList();
            assertEquals(
                    events.stream().map(event -> "id: " + event.cursor()).toList(),
                    response.body().lines().filter(line -> line.startsWith("id: ")).toList());
            return events;
        }

        private static URI base(HttpServer server) {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        @Override
        public void close() {
            client.close();
            server.stop(0);
            requests.shutdownNow();
            host.close();
        }
    }
}
