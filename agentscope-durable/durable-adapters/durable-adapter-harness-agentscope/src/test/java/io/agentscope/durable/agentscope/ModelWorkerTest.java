/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ModelExecutions.Key;
import io.agentscope.durable.ModelExecutions.Outcome;
import io.agentscope.durable.ModelExecutions.Result;
import io.agentscope.durable.ModelExecutions.Status;
import io.agentscope.durable.TransactionalModelExecutionStore;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.TransactionalSessionBackend.StoredContent;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ModelOutputStore;
import io.agentscope.durable.store.ObjectModelOutputStore;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.FileObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ModelWorkerTest {
    private static final SessionKey SESSION = new SessionKey("tenant", "worker");
    private static final ThreadKey THREAD = new ThreadKey(SESSION, "main");
    private static final String ROUTE = "test-model";

    @TempDir Path directory;

    private static ExecutionConfig retry(long delay) {
        return ExecutionConfig.builder()
                .initialBackoff(Duration.ofMillis(delay))
                .maxBackoff(Duration.ofMillis(200))
                .maxAttempts(3)
                .retryOn(ExecutionConfig.RETRYABLE_ERRORS)
                .build();
    }

    @Test
    void queuedChoicesPreserveSubsetsLegacyPayloadsAndNullToolsNode() {
        var names = List.of("second", "first");
        for (ToolChoice choice :
                List.of(
                        new ToolChoice.Auto(names),
                        new ToolChoice.Required(names),
                        new ToolChoice.None(names),
                        new ToolChoice.Specific("first", names))) {
            var options = GenerateOptions.builder().toolChoice(choice).build();
            var queued =
                    QueuedModelRequest.prepare(
                            THREAD, "turn", "call", "fixture", List.of(), List.of(), options);
            var decoded = queued.decodeOptions();
            assertEquals(choice, decoded.getToolChoice());
            assertEquals(names, decoded.getToolChoice().allowedTools());
        }

        var legacyOptions = GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build();
        var legacyQueued =
                QueuedModelRequest.prepare(
                        THREAD, "turn", "call", "fixture", List.of(), List.of(), legacyOptions);
        assertFalse(legacyQueued.options().path("toolChoice").has("tools"));

        // Persisted JSON with explicit "tools": null must decode cleanly without NPE.
        var withNullTools = (ObjectNode) legacyQueued.options().deepCopy();
        ((ObjectNode) withNullTools.get("toolChoice")).putNull("tools");
        var decodedNullTools =
                new QueuedModelRequest(
                                legacyQueued.thread(),
                                legacyQueued.turnId(),
                                legacyQueued.callId(),
                                legacyQueued.model(),
                                legacyQueued.messages(),
                                legacyQueued.tools(),
                                withNullTools,
                                null)
                        .decodeOptions();
        assertEquals(new ToolChoice.Auto(), decodedNullTools.getToolChoice());
        assertTrue(decodedNullTools.getToolChoice().allowedTools().isEmpty());

        // Corrupted persisted JSON with null entry inside "tools" fails with
        // IllegalArgumentException.
        var withNullEntry = (ObjectNode) legacyQueued.options().deepCopy();
        ((ObjectNode) withNullEntry.get("toolChoice")).putArray("tools").add("first").addNull();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new QueuedModelRequest(
                                        legacyQueued.thread(),
                                        legacyQueued.turnId(),
                                        legacyQueued.callId(),
                                        legacyQueued.model(),
                                        legacyQueued.messages(),
                                        legacyQueued.tools(),
                                        withNullEntry,
                                        null)
                                .decodeOptions());

        // Distinct allowedTools subsets produce distinct request digests, while legacy JSON shape
        // without "allowedTools" remains byte-identical.
        assertNotEquals(
                digest(GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build()),
                digest(
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Auto(List.of("first")))
                                .build()));
        assertNotEquals(
                digest(
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Auto(List.of("first")))
                                .build()),
                digest(
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Auto(List.of("second")))
                                .build()));
        assertEquals("{}", DurableJson.value(new ToolChoice.Auto()).toString());
        assertEquals(
                "{\"toolName\":\"first\"}",
                DurableJson.value(new ToolChoice.Specific("first")).toString());
    }

    @Test
    void replayUsesGenerationParametersWithoutHostPolicyOrCredentials() {
        var first =
                GenerateOptions.builder()
                        .temperature(0.4)
                        .toolChoice(new ToolChoice.Auto())
                        .executionConfig(retry(50))
                        .apiKey("fixture-secret")
                        .additionalHeader("X-Token", "fixture-secret")
                        .build();
        var second =
                GenerateOptions.builder()
                        .temperature(0.4)
                        .toolChoice(new ToolChoice.Auto())
                        .executionConfig(retry(100))
                        .build();
        var request =
                QueuedModelRequest.prepare(
                        THREAD, "turn", "call", "fixture", List.of(), List.of(), first);
        assertFalse(request.options().toString().contains("fixture-secret"));
        assertFalse(request.options().has("executionConfig"));
        assertEquals(first.getToolChoice(), request.decodeOptions().getToolChoice());
        assertEquals(
                request.options(),
                QueuedModelRequest.prepare(
                                THREAD, "turn", "call", "fixture", List.of(), List.of(), second)
                        .options());
        assertEquals(digest(first), digest(second));
        var legacy =
                GenerateOptions.builder()
                        .temperature(0.4)
                        .toolChoice(new ToolChoice.Auto())
                        .build();
        String oldHash =
                DurableJson.hash(
                        Map.of(
                                "model",
                                "fixture",
                                "purpose",
                                "REASONING",
                                "messages",
                                List.of(),
                                "tools",
                                List.of(),
                                "options",
                                legacy));
        assertTrue(
                AgentScopeExecutionHost.requestDigest(
                                "fixture", "REASONING", List.of(), List.of(), second)
                        .matches(oldHash));
        assertNotEquals(
                digest(first),
                digest(
                        GenerateOptions.builder()
                                .temperature(0.4)
                                .toolChoice(new ToolChoice.Required())
                                .build()));
        assertNotEquals(
                digest(first),
                digest(
                        GenerateOptions.builder()
                                .temperature(0.5)
                                .toolChoice(new ToolChoice.Auto())
                                .build()));
    }

    private static String digest(GenerateOptions options) {
        return AgentScopeExecutionHost.requestDigest(
                        "fixture", "REASONING", List.of(), List.of(), options)
                .current();
    }

    @Test
    void directModelPersistsTheFinalAnswerWithoutPersistingChunks() {
        var longText = "x".repeat(17_000);
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        assertEquals(
                                Duration.ofMillis(50),
                                options.getExecutionConfig().getInitialBackoff());
                        return Flux.just(chunk("small-"), chunk(longText));
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding ->
                                ReActAgent.builder()
                                        .name("agent")
                                        .model(model)
                                        .modelExecutionConfig(retry(50)),
                        Map.of());
        try (var records = JdbcRecordStore.sqlite(directory.resolve("direct.db"))) {
            var objects = new FileObjectStore(directory.resolve("objects"));
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(new TransactionalSessionBackend(records, objects))
                            .harness("agent", "v1", adapter)
                            .build()) {
                var turn = runtime.createSession(SESSION, "agent").submit("direct", "hello");
                runtime.tick(THREAD);
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status(), turn.status()::toString);
                assertEquals(
                        "small-" + longText,
                        turn.status().output().path("content").get(0).path("text").asText());
                assertTrue(journalChunkReferences(records, objects).isEmpty());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "objects", "offsets"})
    @Timeout(25)
    void workerCommitsOneCompleteResponseAcrossHostReplacement(String outputBackend)
            throws Exception {
        var sqlite = directory.resolve("shared.db");
        var offsets = new CopyOnWriteArrayList<Result>();
        var wakeups = Wakeups.local();
        var local = new AgentScopeAdapterTest.ScriptedModel(false);
        var options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Specific("lookup"))
                        .executionConfig(retry(50))
                        .build();
        String turnId;
        Key call;
        try (var records = JdbcRecordStore.sqlite(sqlite)) {
            var objects = objects(outputBackend, records);
            var ledger = ledger(records, objects, outputBackend, offsets, wakeups);
            try (var runtime =
                    runtime(records, objects, ledger, wakeups, LiveEvents.none(), local, options)) {
                var turn = runtime.createSession(SESSION, "agent").submit("turn", "original input");
                turnId = turn.turnId();
                runtime.tick(THREAD);
                assertEquals(TurnStatus.WAITING, turn.status().status(), turn.status()::toString);
                call = ledger.ready(ROUTE, 5).get(0);
                assertEquals(turnId, call.turnId());
            }
        }
        var previewAttempts = new CopyOnWriteArrayList<LiveEvent>();
        var previewDelivery =
                new LiveEvents() {
                    @Override
                    public void publish(LiveEvent event) {
                        previewAttempts.add(event);
                        throw new IllegalStateException("preview transport unavailable");
                    }

                    @Override
                    public AutoCloseable subscribe(Consumer<LiveEvent> listener) {
                        throw new UnsupportedOperationException();
                    }
                };
        var providerCalls = new AtomicInteger();
        var lastChunk = Sinks.<ChatResponse>one();
        var firstChunk = new CountDownLatch(1);
        var provider =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions prepared) {
                        providerCalls.incrementAndGet();
                        assertTrue(
                                messages.stream()
                                        .anyMatch(
                                                m -> "original input".equals(m.getTextContent())));
                        assertEquals(options.getToolChoice(), prepared.getToolChoice());
                        assertEquals(2, prepared.getExecutionConfig().getMaxAttempts());
                        return Flux.concat(
                                Flux.just(chunk("first-")),
                                Mono.defer(
                                        () -> {
                                            firstChunk.countDown();
                                            return lastChunk.asMono();
                                        }));
                    }
                };
        try (var workerRecords = JdbcRecordStore.sqlite(sqlite);
                var readerRecords = JdbcRecordStore.sqlite(sqlite)) {
            var workerObjects = objects(outputBackend, workerRecords);
            var readerObjects = objects(outputBackend, readerRecords);
            var workerLedger =
                    ledger(workerRecords, workerObjects, outputBackend, offsets, wakeups);
            // A lost notification cannot hide a committed result or its ready Turn.
            var readerLedger =
                    ledger(readerRecords, readerObjects, outputBackend, offsets, Wakeups.none());
            try (var worker =
                            new ModelWorker(
                                    workerLedger,
                                    ROUTE,
                                    ModelExecutor.using(
                                            name -> {
                                                assertEquals("fixture", name);
                                                return provider;
                                            },
                                            DurableSettings.builder()
                                                    .modelRetry(new RecoveryPolicy(1, 100, 1000))
                                                    .build()),
                                    Duration.ofSeconds(30),
                                    Duration.ofMillis(100),
                                    new ModelWorker.Previews(
                                            previewDelivery,
                                            (request, chunk) -> chunk.getContent()));
                    var replacement =
                            runtime(
                                    readerRecords,
                                    readerObjects,
                                    readerLedger,
                                    Wakeups.none(),
                                    LiveEvents.none(),
                                    local,
                                    options)) {
                worker.start();
                assertTrue(firstChunk.await(8, TimeUnit.SECONDS));
                assertEquals(1, previewAttempts.size());
                assertEquals("message.delta", previewAttempts.get(0).type());
                assertEquals("first-", previewAttempts.get(0).data().path("text").asText());
                assertEquals(Status.RUNNING, readerLedger.query(call).status());
                assertNull(readerLedger.query(call).response());
                assertTrue(offsets.isEmpty());
                var turn = replacement.getSession(SESSION).getTurn(turnId);
                long end = System.nanoTime() + Duration.ofSeconds(12).toNanos();
                assertEquals(Sinks.EmitResult.OK, lastChunk.tryEmitValue(chunk("second")));
                while (!turn.status().status().terminal() && System.nanoTime() < end) {
                    replacement.tick(THREAD);
                    Thread.sleep(10);
                }
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status(), turn.status()::toString);
                assertEquals(
                        "first-second",
                        turn.status().output().path("content").get(0).path("text").asText());
                assertEquals(1, turn.usage().total().calls());
                var view = readerLedger.query(call);
                assertEquals(Status.SUCCEEDED, view.outcome().status());
                assertEquals(
                        "first-second",
                        view.response().path("content").get(0).path("text").asText());
                if ("offsets".equals(outputBackend)) assertEquals(1, offsets.size());
                assertEquals(1, providerCalls.get());
                assertTrue(local.inputs.isEmpty());
                assertTrue(journalChunkReferences(readerRecords, readerObjects).isEmpty());
                if (!"sqlite".equals(outputBackend)) {
                    readerRecords.snapshot(
                            call.storageKey(),
                            tx -> {
                                var parts = tx.keys("model-execution:", null, 50);
                                assertTrue(
                                        parts.stream().noneMatch(part -> part.contains(":batch:")));
                                assertFalse(
                                        parts.stream()
                                                .map(tx::get)
                                                .map(JsonNode::toString)
                                                .anyMatch(value -> value.contains("first-")));
                                return null;
                            });
                }
            }
        }
    }

    @Test
    // The method busy-waits for a 500ms lease to expire and be recovered before the
    // takeover assertions; under -T1C contention on ubuntu-latest that wait plus the
    // surrounding SQLite transactions outlived the previous 10s deadline (CI run on head
    // e256b1f819, 2026-12-20, elapsed 10.04s). 30s is the established deflake tier; the
    // green path still finishes in seconds.
    @Timeout(30)
    void liveLeaseRejectsDuplicateAndExpiredProviderIsUnknown() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("leases.db"))) {
            var objects = new RecordObjectStore(records);
            var ledger =
                    new TransactionalModelExecutionStore(
                            records, new ObjectModelOutputStore(objects), Wakeups.none());
            try (var runtime =
                    runtime(
                            records,
                            objects,
                            ledger,
                            Wakeups.none(),
                            LiveEvents.none(),
                            new AgentScopeAdapterTest.ScriptedModel(false),
                            GenerateOptions.builder().build())) {
                var turn = runtime.createSession(SESSION, "agent").submit("one", "hello");
                runtime.tick(THREAD);
                var call = ledger.ready(ROUTE, 1).get(0);
                assertTrue(
                        ledger.claim(call, "unrelated-route", "wrong", Duration.ofSeconds(5))
                                .isEmpty());
                var lease =
                        ledger.claim(call, ROUTE, "original", Duration.ofMillis(500)).orElseThrow();
                ledger.begin(lease);
                assertTrue(ledger.claim(call, "duplicate", Duration.ofSeconds(1)).isEmpty());
                while (ledger.ready(ROUTE, 1).isEmpty()) Thread.sleep(10);
                assertTrue(ledger.claim(call, ROUTE, "takeover", Duration.ofSeconds(1)).isEmpty());
                assertEquals(Status.UNKNOWN, ledger.query(call).outcome().status());
                var error =
                        assertThrows(
                                DurableException.class,
                                () ->
                                        ledger.complete(
                                                lease,
                                                new Outcome(Status.SUCCEEDED, null, false),
                                                DurableJson.value(chunk("stale"))));
                assertEquals(DurableException.Code.FENCED, error.code());
                runtime.tick(THREAD);
                assertEquals(TurnStatus.FAILED, turn.status().status());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void cleanEofFromModelIsAFailedAttemptAndDurableCanRecover(boolean deliverPartial)
            throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        int attempt = requests.incrementAndGet();
                        String body =
                                attempt == 1
                                        ? (deliverPartial ? frame("partial", null) : "")
                                        : frame("recovered", "stop") + "data: [DONE]\n\n";
                        var bytes = body.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        try (var records = JdbcRecordStore.sqlite(directory.resolve("upstream-disconnect.db"))) {
            var objects = new RecordObjectStore(records);
            var ledger =
                    new TransactionalModelExecutionStore(
                            records, new ObjectModelOutputStore(objects), Wakeups.none());
            var model = httpModel(server);
            try (var runtime =
                            runtime(
                                    records,
                                    objects,
                                    ledger,
                                    Wakeups.none(),
                                    LiveEvents.none(),
                                    new AgentScopeAdapterTest.ScriptedModel(false),
                                    GenerateOptions.builder().build());
                    var worker =
                            new ModelWorker(ledger, ROUTE, ModelExecutor.using(name -> model))) {
                var turn = runtime.createSession(SESSION, "agent").submit("upstream-eof", "hello");
                runtime.tick(THREAD);
                var failedCall = ledger.ready(ROUTE, 1).get(0);
                worker.tick();
                var failed = ledger.query(failedCall).outcome();
                assertEquals(Status.FAILED, failed.status());
                assertTrue(failed.retryable());
                assertEquals(1, requests.get());
                runtime.tick(THREAD);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (ledger.ready(ROUTE, 1).isEmpty() && System.nanoTime() < until) {
                    runtime.tick(THREAD);
                    Thread.sleep(25);
                }
                var recoveredCall = ledger.ready(ROUTE, 1).get(0);
                assertEquals(failedCall.turnId(), recoveredCall.turnId());
                assertTrue(!failedCall.callId().equals(recoveredCall.callId()));
                worker.tick();
                runtime.tick(THREAD);
                assertEquals(
                        TurnStatus.SUCCEEDED, turn.status().status(), turn.status().toString());
                assertEquals(
                        "recovered",
                        turn.status().output().path("content").get(0).path("text").asText());
                assertEquals(2, requests.get());
                assertEquals(2, turn.usage().total().calls());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void cancellingATurnReleasesTheUpstreamHttpStream() throws Exception {
        var started = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        var server =
                reactor.netty.http.server.HttpServer.create()
                        .host("127.0.0.1")
                        .handle(
                                (request, response) ->
                                        response.header("Content-Type", "text/event-stream")
                                                .sendString(
                                                        Flux.concat(
                                                                        Mono.just(
                                                                                frame(
                                                                                        "partial",
                                                                                        null)),
                                                                        Flux.<String>never())
                                                                .doOnCancel(
                                                                        disconnected::countDown)))
                        .bindNow();
        try (var records = JdbcRecordStore.sqlite(directory.resolve("upstream-cancel.db"))) {
            var objects = new RecordObjectStore(records);
            var ledger =
                    new TransactionalModelExecutionStore(
                            records, new ObjectModelOutputStore(objects), Wakeups.none());
            var model = httpModel(server.port());
            try (var runtime =
                            runtime(
                                    records,
                                    objects,
                                    ledger,
                                    Wakeups.none(),
                                    LiveEvents.none(),
                                    new AgentScopeAdapterTest.ScriptedModel(false),
                                    GenerateOptions.builder().build());
                    var worker =
                            new ModelWorker(
                                    ledger,
                                    ROUTE,
                                    request ->
                                            ModelExecutor.using(name -> model)
                                                    .execute(request)
                                                    .doOnNext(chunk -> started.countDown()),
                                    Duration.ofMillis(800),
                                    Duration.ofMillis(20))) {
                var turn =
                        runtime.createSession(SESSION, "agent").submit("upstream-cancel", "hello");
                runtime.tick(THREAD);
                worker.start();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                turn.cancel("cancel-model");
                runtime.tick(THREAD);
                assertTrue(disconnected.await(5, TimeUnit.SECONDS));
                assertEquals(
                        TurnStatus.CANCELLED, turn.status().status(), turn.status().toString());
            }
        } finally {
            server.disposeNow();
        }
    }

    private static OpenAIChatModel httpModel(HttpServer server) {
        return httpModel(server.getAddress().getPort());
    }

    private static OpenAIChatModel httpModel(int port) {
        return OpenAIChatModel.builder()
                .apiKey("local-test-key")
                .baseUrl("http://127.0.0.1:" + port + "/v1")
                .modelName("fixture")
                .stream(true)
                .build();
    }

    private static String frame(String content, String finishReason) {
        return "data: "
                + DurableJson.value(
                        Map.of(
                                "id",
                                "local-model",
                                "object",
                                "chat.completion.chunk",
                                "model",
                                "fixture",
                                "choices",
                                List.of(
                                        Map.of(
                                                "index",
                                                0,
                                                "delta",
                                                Map.of("role", "assistant", "content", content),
                                                "finish_reason",
                                                finishReason == null
                                                        ? DurableJson.parse("null")
                                                        : DurableJson.value(finishReason)))))
                + "\n\n";
    }

    private static List<Boolean> journalChunkReferences(
            JdbcRecordStore records, ObjectStore objects) {
        var prefix = "thread-data:" + DurableJson.hash(THREAD.threadId()) + ":journal:";
        var journal =
                records.snapshot(
                        THREAD.storageKey(),
                        tx ->
                                tx.keys(prefix, null, 1000).stream()
                                        .map(tx::get)
                                        .map(
                                                value ->
                                                        DurableJson.convert(
                                                                value, StoredContent.class))
                                        .toList());
        return journal.stream()
                .filter(
                        stored -> {
                            var event =
                                    stored.reference() == null
                                            ? stored.inline()
                                            : DurableJson.parse(
                                                    new String(
                                                            objects.read(stored.reference()),
                                                            StandardCharsets.UTF_8));
                            return "model/chunk".equals(event.path("type").asText());
                        })
                .map(stored -> stored.reference() != null)
                .toList();
    }

    private ObjectStore objects(String type, JdbcRecordStore records) {
        return "sqlite".equals(type)
                ? new RecordObjectStore(records)
                : new FileObjectStore(directory.resolve("objects"));
    }

    private static TransactionalModelExecutionStore ledger(
            JdbcRecordStore records,
            ObjectStore objects,
            String type,
            List<Result> offsets,
            Wakeups wakeups) {
        ModelOutputStore outputs =
                "offsets".equals(type)
                        ? new ModelOutputStore() {
                            @Override
                            public JsonNode write(Result result) {
                                synchronized (offsets) {
                                    int offset = offsets.size();
                                    offsets.add(result);
                                    return DurableJson.value(
                                            Map.of("partition", 0, "offset", offset));
                                }
                            }

                            @Override
                            public Result read(JsonNode locator) {
                                return offsets.get(locator.path("offset").asInt());
                            }
                        }
                        : new ObjectModelOutputStore(objects);
        return new TransactionalModelExecutionStore(records, outputs, wakeups);
    }

    private static DurableRuntime runtime(
            JdbcRecordStore records,
            ObjectStore objects,
            TransactionalModelExecutionStore ledger,
            Wakeups wakeups,
            LiveEvents live,
            Model local,
            GenerateOptions options) {
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding ->
                                        ReActAgent.builder()
                                                .name("agent")
                                                .model(local)
                                                .generateOptions(options),
                                Map.of())
                        .withModelExecutions(ledger, ROUTE, Duration.ofSeconds(10));
        return DurableRuntime.builder()
                .backend(new TransactionalSessionBackend(records, objects).withWakeups(wakeups))
                .liveEvents(live)
                .harness("agent", "v1", adapter)
                .build();
    }

    private static ChatResponse chunk(String text) {
        return ChatResponse.builder()
                .id("response")
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }
}
