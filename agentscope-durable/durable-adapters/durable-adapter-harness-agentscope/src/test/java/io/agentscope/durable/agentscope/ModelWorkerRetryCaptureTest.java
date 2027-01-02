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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRequestObserver;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ModelExecutions.Request;
import io.agentscope.durable.ModelExecutions.Status;
import io.agentscope.durable.ModelExecutions.View;
import io.agentscope.durable.TransactionalModelExecutionStore;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectModelOutputStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

@Timeout(12)
class ModelWorkerRetryCaptureTest {
    private static final SessionKey SESSION = new SessionKey("tenant", "retry-capture");
    private static final ThreadKey THREAD = new ThreadKey(SESSION, "main");
    private static final String ROUTE = "test-model";
    private static final DurableSettings SETTINGS =
            DurableSettings.builder().modelRetry(new RecoveryPolicy(1, 1, 1)).build();

    @TempDir Path directory;

    private static ChatUsage usage(int input, int output) {
        return ChatUsage.builder().inputTokens(input).outputTokens(output).build();
    }

    private static ChatResponse metadataChunk(
            String id, ChatUsage usage, Map<String, Object> metadata) {
        return ChatResponse.builder()
                .id(id)
                .content(List.of())
                .usage(usage)
                .metadata(metadata)
                .build();
    }

    private static ChatResponse textChunk(String id, String text, String finishReason) {
        return ChatResponse.builder()
                .id(id)
                .content(List.of(TextBlock.builder().text(text).build()))
                .finishReason(finishReason)
                .build();
    }

    private static Flux<ChatResponse> failAfterMetadata() {
        return Flux.concat(
                Flux.just(
                        metadataChunk(
                                "failed-attempt", usage(17, 0), Map.of("firstOnly", "stale"))),
                Flux.error(new IOException("synthetic provider disconnect")));
    }

    private static Model model(
            AtomicInteger subscriptions, IntFunction<Flux<ChatResponse>> replies) {
        return new Model() {
            @Override
            public String getModelName() {
                return "fixture";
            }

            @Override
            public boolean observesProviderAttempts() {
                return true;
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                assertEquals(2, options.getExecutionConfig().getMaxAttempts());
                return ModelUtils.applyTimeoutAndRetry(
                        Flux.defer(() -> replies.apply(subscriptions.incrementAndGet())),
                        options,
                        null,
                        getModelName(),
                        "fixture");
            }
        };
    }

    private View runWorker(Model provider) {
        return runWorker(ModelExecutor.using(name -> provider, SETTINGS));
    }

    private View runWorker(ModelExecutor executor) {
        var path = directory.resolve("worker.db");
        QueuedModelRequest request;
        try (var records = JdbcRecordStore.sqlite(path)) {
            var objects = new RecordObjectStore(records);
            var backend = new TransactionalSessionBackend(records, objects);
            backend.create(
                    new SessionSpec(
                            SESSION,
                            new ThreadBinding("fixture", "v1", "v1"),
                            DurableJson.value(null)));
            var receipt = backend.submit(THREAD, "request", DurableJson.value("hello"));
            request =
                    QueuedModelRequest.prepare(
                            THREAD,
                            receipt.turnId(),
                            "call",
                            "fixture",
                            List.of(),
                            List.of(),
                            GenerateOptions.builder().build());
            var ledger =
                    new TransactionalModelExecutionStore(
                            records, new ObjectModelOutputStore(objects), Wakeups.none());
            ledger.submit(new Request(request.executionKey(), ROUTE, DurableJson.value(request)));
            try (var worker = new ModelWorker(ledger, ROUTE, executor)) {
                assertEquals(List.of(request.executionKey()), ledger.ready(ROUTE, 1));
                worker.tick();
            }
            assertTrue(ledger.ready(ROUTE, 1).isEmpty());
        }
        // Reopen the actual database and read the persisted final result, not the capture itself.
        try (var records = JdbcRecordStore.sqlite(path)) {
            var ledger =
                    new TransactionalModelExecutionStore(
                            records,
                            new ObjectModelOutputStore(new RecordObjectStore(records)),
                            Wakeups.none());
            return ledger.query(request.executionKey());
        }
    }

    private static JsonNode recovered(
            View view, AtomicInteger subscriptions, int expectedAttempts) {
        assertEquals(Status.SUCCEEDED, view.status(), view::toString);
        assertEquals(expectedAttempts, subscriptions.get());
        var response = view.response();
        assertEquals("winning-attempt", response.path("id").asText());
        assertEquals("recovered", response.path("content").get(0).path("text").asText());
        assertEquals("stop", response.path("finishReason").asText());
        return response;
    }

    @Test
    void retrySuccessWithoutOptionalFieldsDoesNotRetainFailedAttempt() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterMetadata()
                                        : Flux.just(
                                                textChunk("winning-attempt", "recovered", "stop")));
        var response = recovered(runWorker(provider), subscriptions, 2);
        assertAll(
                () ->
                        assertFalse(
                                response.hasNonNull("usage"),
                                "successful attempt had no usage: " + response),
                () ->
                        assertFalse(
                                response.path("metadata").has("firstOnly"),
                                "failed-attempt metadata: " + response));
    }

    @Test
    void retrySuccessWithOwnOptionalFieldsDoesNotRetainFailedAttempt() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterMetadata()
                                        : Flux.just(
                                                metadataChunk(
                                                        "winning-attempt",
                                                        usage(5, 2),
                                                        Map.of("winnerOnly", "fresh")),
                                                textChunk("winning-attempt", "recovered", "stop")));
        var response = recovered(runWorker(provider), subscriptions, 2);
        assertEquals(5, response.path("usage").path("inputTokens").asInt());
        assertEquals(2, response.path("usage").path("outputTokens").asInt());
        assertEquals("fresh", response.path("metadata").path("winnerOnly").asText());
        assertFalse(
                response.path("metadata").has("firstOnly"), "failed-attempt metadata: " + response);
    }

    @Test
    void singleAttemptRetainsCumulativeMetadataAndUsage() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                Flux.just(
                                        metadataChunk(
                                                "winning-attempt",
                                                usage(5, 2),
                                                Map.of("earlier", "same attempt")),
                                        metadataChunk(
                                                "winning-attempt",
                                                null,
                                                Map.of("later", "same attempt")),
                                        textChunk("winning-attempt", "recovered", "stop")));
        var response = recovered(runWorker(provider), subscriptions, 1);
        assertEquals(5, response.path("usage").path("inputTokens").asInt());
        assertEquals(2, response.path("usage").path("outputTokens").asInt());
        assertEquals("same attempt", response.path("metadata").path("earlier").asText());
        assertEquals("same attempt", response.path("metadata").path("later").asText());
    }

    @Test
    void plainCustomExecutorRetainsSameAttemptFieldsAndContext() {
        var subscriptions = new AtomicInteger();
        ModelExecutor executor =
                request ->
                        Flux.deferContextual(
                                        context -> {
                                            assertEquals("custom-value", context.get("custom-key"));
                                            subscriptions.incrementAndGet();
                                            return Flux.just(
                                                    metadataChunk(
                                                            "winning-attempt",
                                                            usage(5, 2),
                                                            Map.of("custom", "present")),
                                                    textChunk(
                                                            "winning-attempt",
                                                            "recovered",
                                                            "stop"));
                                        })
                                .contextWrite(context -> context.put("custom-key", "custom-value"));
        var response = recovered(runWorker(executor), subscriptions, 1);
        assertEquals(5, response.path("usage").path("inputTokens").asInt());
        assertEquals(2, response.path("usage").path("outputTokens").asInt());
        assertEquals("present", response.path("metadata").path("custom").asText());
    }

    @Test
    void visiblePartialOutputStillPreventsProviderRetry() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? Flux.concat(
                                                Flux.just(
                                                        textChunk(
                                                                "failed-attempt", "partial", null)),
                                                Flux.error(
                                                        new IOException(
                                                                "synthetic provider disconnect")))
                                        : Flux.just(
                                                textChunk("winning-attempt", "recovered", "stop")));
        var view = runWorker(provider);
        assertEquals(Status.FAILED, view.status());
        assertEquals(1, subscriptions.get());
        assertTrue(view.outcome().retryable());
        assertNull(view.response());
    }

    private static ChatResponse noArgsToolChunk(String finishReason) {
        return ChatResponse.builder()
                .id("winning-attempt")
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .id("winner-tool")
                                        .name("noop")
                                        .input(Map.of())
                                        .build()))
                .finishReason(finishReason)
                .build();
    }

    private static Flux<ChatResponse> failAfterTerminationMetadata(String reason) {
        var metadata =
                "incomplete".equals(reason)
                        ? Map.<String, Object>of(
                                "openai.response.incomplete_reason", "max_output_tokens")
                        : Map.<String, Object>of();
        return Flux.concat(
                Flux.just(
                        ChatResponse.builder()
                                .id("failed-attempt")
                                .content(List.of())
                                .finishReason(reason)
                                .metadata(metadata)
                                .build()),
                Flux.error(new IOException("synthetic provider disconnect")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "incomplete"})
    void retryDoesNotMarkWinningNoArgToolCallMalformed(String oldReason) {
        var subscriptions = new AtomicInteger();
        // Missing finish reason is supported; an incomplete status without an output-limit cause
        // likewise must not inherit the old attempt's output-limit classification.
        String winningReason = "incomplete".equals(oldReason) ? "incomplete" : null;
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterTerminationMetadata(oldReason)
                                        : Flux.just(noArgsToolChunk(winningReason)));
        var view = runWorker(provider);
        assertEquals(Status.SUCCEEDED, view.status());
        assertEquals(2, subscriptions.get());
        var response = view.response();
        var block = response.path("content").get(0);
        assertEquals("winner-tool", block.path("id").asText());
        assertEquals("{}", block.path("content").asText());
        assertFalse(
                block.path("metadata").path(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS).asBoolean(),
                "winning tool call was incorrectly marked malformed: " + response);
        if (winningReason == null) assertFalse(response.hasNonNull("finishReason"));
        else assertEquals(winningReason, response.path("finishReason").asText());
        assertFalse(response.path("metadata").has("openai.response.incomplete_reason"));
    }

    @Test
    void winningExplicitFinishReasonOverridesOldTruncation() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterTerminationMetadata("length")
                                        : Flux.just(noArgsToolChunk("tool_calls")));
        var result = runWorker(provider);
        assertEquals(Status.SUCCEEDED, result.status());
        assertEquals(2, subscriptions.get());
        assertEquals("tool_calls", result.response().path("finishReason").asText());
        assertFalse(
                result.response()
                        .path("content")
                        .get(0)
                        .path("metadata")
                        .path(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS)
                        .asBoolean());
    }

    @Test
    void actualSingleAttemptTruncationStillMarksAmbiguousArguments() {
        var subscriptions = new AtomicInteger();
        var result =
                runWorker(
                        model(
                                subscriptions,
                                n ->
                                        Flux.just(
                                                noArgsToolChunk(null),
                                                ChatResponse.builder()
                                                        .id("winning-attempt")
                                                        .content(List.of())
                                                        .finishReason("length")
                                                        .build())));
        assertEquals(Status.SUCCEEDED, result.status());
        assertEquals(1, subscriptions.get());
        assertEquals("length", result.response().path("finishReason").asText());
        assertTrue(
                result.response()
                        .path("content")
                        .get(0)
                        .path("metadata")
                        .path(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS)
                        .asBoolean());
    }

    @Test
    void successfulEmptyRetryDoesNotUsePreviousResponseId() {
        var subscriptions = new AtomicInteger();
        var result =
                runWorker(model(subscriptions, n -> n == 1 ? failAfterMetadata() : Flux.empty()));
        assertEquals(Status.SUCCEEDED, result.status());
        assertEquals(2, subscriptions.get());
        assertTrue(result.response().path("content").isEmpty());
        assertFalse(result.response().path("id").asText().isEmpty());
        assertNotEquals("failed-attempt", result.response().path("id").asText());
    }

    @Test
    void attemptResetDoesNotResetCumulativeCaptureByteLimit() {
        var capture = new ModelCapture();
        var response = metadataChunk("first", null, Map.of("data", "x".repeat(8 * 1024 * 1024)));
        capture.accept(response);
        capture.nextAttempt();
        var error = assertThrows(DurableException.class, () -> capture.accept(response));
        assertEquals(DurableException.Code.INVALID, error.code());
        assertEquals("Model response exceeds capture limit", error.getMessage());
    }

    @Test
    void directAttemptResetDoesNotCarryOldTruncationIntoWinningToolCall() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterTerminationMetadata("length")
                                        : Flux.just(noArgsToolChunk(null)));
        var response = captureThroughDirectAttemptBoundary(provider);
        assertEquals(2, subscriptions.get());
        assertNull(response.getFinishReason());
        var toolCall = (ToolUseBlock) response.getContent().get(0);
        assertEquals("winner-tool", toolCall.getId());
        assertFalse(toolCall.hasMalformedArguments());
    }

    @Test
    void existingDirectAttemptBoundaryClearsFailedAttemptCapture() {
        var subscriptions = new AtomicInteger();
        var provider =
                model(
                        subscriptions,
                        n ->
                                n == 1
                                        ? failAfterMetadata()
                                        : Flux.just(
                                                textChunk("winning-attempt", "recovered", "stop")));
        var response = captureThroughDirectAttemptBoundary(provider);
        assertEquals(2, subscriptions.get());
        assertEquals("stop", response.getFinishReason());
        assertNull(response.getUsage());
        assertTrue(response.getMetadata().isEmpty());
        assertEquals("recovered", ((TextBlock) response.getContent().get(0)).getText());
    }

    private static ChatResponse captureThroughDirectAttemptBoundary(Model provider) {
        var boundaries = new AtomicInteger();
        var capture = new ModelCapture();
        // The direct BackendThreadJournal already invokes nextAttempt at model/request_started.
        // Exercise the same actual observer/reset boundary (not the whole direct runtime journal).
        ModelRequestObserver observer =
                (source, name, id) -> {
                    boundaries.incrementAndGet();
                    capture.nextAttempt();
                    return source;
                };
        var request =
                QueuedModelRequest.prepare(
                        THREAD,
                        "turn",
                        "call",
                        "fixture",
                        List.of(),
                        List.of(),
                        GenerateOptions.builder().build());
        ModelExecutor.using(name -> provider, SETTINGS)
                .execute(request)
                .doOnNext(capture::accept)
                .contextWrite(context -> context.put(ModelRequestObserver.class, observer))
                .then()
                .block(Duration.ofSeconds(5));
        assertEquals(2, boundaries.get());
        return capture.finalResponse();
    }
}
