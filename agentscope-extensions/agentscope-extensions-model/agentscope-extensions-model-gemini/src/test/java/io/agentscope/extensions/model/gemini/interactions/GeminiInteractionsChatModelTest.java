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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.gaos.models.errors.CreateInteractionClientError;
import com.google.genai.gaos.models.errors.CreateInteractionServerError;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.interactions.InteractionCompletedEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEStreamEvent;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteractionStatus;
import com.google.genai.gaos.models.interactions.InteractionStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.StepDelta;
import com.google.genai.gaos.models.interactions.StepStart;
import com.google.genai.gaos.models.interactions.StepStop;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.TextDelta;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.models.operations.CreateInteractionResponse;
import com.google.genai.gaos.utils.EventStream;
import com.google.genai.gaos.utils.Headers;
import com.google.genai.gaos.utils.JSON;
import com.google.genai.gaos.utils.transport.HttpRequest;
import com.google.genai.gaos.utils.transport.HttpResponse;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.transport.ProxyConfig;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

@Tag("unit")
class GeminiInteractionsChatModelTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testBuilderCapabilitiesHttpProxyAndClose() {
        ProxyConfig proxy = ProxyConfig.http("proxy.local", 8080);
        try (GeminiInteractionsChatModel model =
                GeminiInteractionsChatModel.builder()
                        .apiKey("test-key")
                        .baseUrl("https://custom.example.com")
                        .httpOptions(HttpOptions.builder().timeout(5000).build())
                        .clientOptions(ClientOptions.builder().maxConnections(16).build())
                        .proxy(proxy)
                        .modelName(MODEL)
                        .streamEnabled(false)
                        .build()) {
            assertEquals(MODEL, model.getModelName());
            assertTrue(model.supportsNativeStructuredOutput());
            assertTrue(model.supportsNativeStructuredOutputWithTools());
            assertTrue(model.supportsToolChoiceSpecific());
            assertEquals(
                    ModelContextWindows.resolve(MODEL, ModelContextWindows.GEMINI),
                    model.getContextWindowSize());
            assertEquals("https://custom.example.com", model.getHttpOptions().baseUrl().orElse(""));
            assertTrue(model.getClientOptions().proxyOptions().isPresent());
        }
    }

    @Test
    void testEnforcesStatelessFlagsAndModelSchedulersInStreamingAndUnary() throws Exception {
        List<CreateInteractionRequest> captured = new CopyOnWriteArrayList<>();
        AtomicReference<String> unaryExecutorThread = new AtomicReference<>();
        AtomicReference<String> streamExecutorThread = new AtomicReference<>();
        AtomicReference<String> downstreamThread = new AtomicReference<>();

        GeminiInteractionsChatModel unaryModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        null,
                        null,
                        req -> {
                            captured.add(req);
                            unaryExecutorThread.set(Thread.currentThread().getName());
                            return unaryResponse(
                                    Interaction.builder()
                                            .id("ix_u1")
                                            .status(InteractionStatus.COMPLETED)
                                            .steps(
                                                    List.of(
                                                            ModelOutputStep.builder()
                                                                    .content(
                                                                            List.of(
                                                                                    new TextContent(
                                                                                            "ok")))
                                                                    .build()))
                                            .build());
                        });

        ChatResponse unaryResp =
                unaryModel.stream(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder().build())
                        .doOnNext(r -> downstreamThread.set(Thread.currentThread().getName()))
                        .blockLast();

        assertNotNull(unaryResp);
        assertEquals(
                "ok", assertInstanceOf(TextBlock.class, unaryResp.getContent().get(0)).getText());
        assertTrue(unaryExecutorThread.get().startsWith("agentscope-model-request"));
        assertTrue(downstreamThread.get().startsWith("agentscope-model-response"));
        CreateInteractionRequest unaryReq = captured.get(0);
        assertFalse(unaryReq.automaticContinuation().orElseThrow());
        CreateModelInteraction unaryBody =
                unaryReq.body().orElseThrow().createModelInteraction().orElseThrow();
        assertFalse(unaryBody.store().orElseThrow());
        assertFalse(unaryBody.stream().orElseThrow());

        GeminiInteractionsChatModel streamModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        null,
                        null,
                        req -> {
                            captured.add(req);
                            streamExecutorThread.set(Thread.currentThread().getName());
                            return streamResponse(
                                    sseStream(
                                            StepStart.builder()
                                                    .index(0)
                                                    .step(ModelOutputStep.builder().build())
                                                    .build(),
                                            StepDelta.builder()
                                                    .index(0)
                                                    .delta(
                                                            TextDelta.builder()
                                                                    .text("streamed")
                                                                    .build())
                                                    .build(),
                                            StepStop.builder().index(0).build(),
                                            InteractionCompletedEvent.builder()
                                                    .interaction(
                                                            InteractionSseEventInteraction.builder()
                                                                    .id("ix_s1")
                                                                    .status(
                                                                            InteractionSseEventInteractionStatus
                                                                                    .COMPLETED)
                                                                    .build())
                                                    .build()));
                        });

        List<ChatResponse> streamed =
                streamModel.stream(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder().build())
                        .doOnNext(r -> downstreamThread.set(Thread.currentThread().getName()))
                        .collectList()
                        .block();

        assertNotNull(streamed);
        assertEquals(2, streamed.size());
        assertTrue(streamExecutorThread.get().startsWith("agentscope-model-stream"));
        assertTrue(downstreamThread.get().startsWith("agentscope-model-response"));
        CreateInteractionRequest streamReq = captured.get(1);
        assertFalse(streamReq.automaticContinuation().orElseThrow());
        CreateModelInteraction streamBody =
                streamReq.body().orElseThrow().createModelInteraction().orElseThrow();
        assertFalse(streamBody.store().orElseThrow());
        assertTrue(streamBody.stream().orElseThrow());
    }

    @Test
    void testStreamingRequestPreparationRunsOnRequestScheduler() {
        AtomicReference<String> formatterThread = new AtomicReference<>();
        InteractionsMultiAgentFormatter formatter =
                new InteractionsMultiAgentFormatter() {
                    @Override
                    public FormattedSteps format(List<Msg> messages) {
                        formatterThread.set(Thread.currentThread().getName());
                        return super.format(messages);
                    }
                };
        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        null,
                        formatter,
                        req ->
                                streamResponse(
                                        sseStream(
                                                InteractionCompletedEvent.builder()
                                                        .interaction(
                                                                InteractionSseEventInteraction
                                                                        .builder()
                                                                        .id("ix_sched")
                                                                        .status(
                                                                                InteractionSseEventInteractionStatus
                                                                                        .COMPLETED)
                                                                        .build())
                                                        .build())));

        Scheduler callerScheduler = Schedulers.newSingle("gemini-interactions-caller");
        try {
            StepVerifier.create(
                            model.stream(
                                            List.of(userMsg("hi")),
                                            List.of(),
                                            GenerateOptions.builder().build())
                                    .subscribeOn(callerScheduler))
                    .expectNextCount(1)
                    .verifyComplete();
        } finally {
            callerScheduler.dispose();
        }
        assertTrue(formatterThread.get().startsWith("agentscope-model-request"));
    }

    @Test
    void testModuleDefaultsEnableTimeoutAndRetryWithoutReplacingCustomRetryOn() {
        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key", null, MODEL, false, null, null, req -> unaryResponse(null));

        ExecutionConfig executionConfig = model.getDefaultOptions().getExecutionConfig();
        assertNotNull(executionConfig);
        assertEquals(ExecutionConfig.MODEL_DEFAULTS.getTimeout(), executionConfig.getTimeout());
        assertEquals(
                ExecutionConfig.MODEL_DEFAULTS.getMaxAttempts(), executionConfig.getMaxAttempts());
        assertNotNull(executionConfig.getRetryOn());

        Predicate<Throwable> customRetryOn = error -> false;
        GenerateOptions customDefaults =
                GenerateOptions.builder()
                        .executionConfig(ExecutionConfig.builder().retryOn(customRetryOn).build())
                        .build();
        GeminiInteractionsChatModel customModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        customDefaults,
                        null,
                        req -> unaryResponse(null));
        assertSame(
                customRetryOn, customModel.getDefaultOptions().getExecutionConfig().getRetryOn());
    }

    @Test
    void testRetryPolicyRetriesTransientErrorsAndSkipsNonRetryableAndSupportsCustomRetryOn() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionConfig fastRetryConfig =
                ExecutionConfig.builder()
                        .maxAttempts(3)
                        .initialBackoff(Duration.ofMillis(5))
                        .maxBackoff(Duration.ofMillis(10))
                        .build();

        GeminiInteractionsChatModel retryModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        GenerateOptions.builder().executionConfig(fastRetryConfig).build(),
                        null,
                        req -> {
                            int n = attempts.incrementAndGet();
                            if (n == 1) {
                                throw new CreateInteractionClientError(
                                        429,
                                        new byte[0],
                                        rawHttpResponse(429, "{}"),
                                        new CreateInteractionClientError.Data(
                                                new Error("resource_exhausted", "rate limit")),
                                        null);
                            }
                            if (n == 2) {
                                throw new GenAiIOException("transient io", new IOException("eof"));
                            }
                            return unaryResponse(
                                    Interaction.builder()
                                            .id("ix_retry")
                                            .status(InteractionStatus.COMPLETED)
                                            .outputText("recovered")
                                            .build());
                        });

        ChatResponse recovered =
                retryModel.stream(List.of(userMsg("retry")), List.of(), null).blockLast();
        assertNotNull(recovered);
        assertEquals(3, attempts.get());
        assertEquals(
                "recovered",
                assertInstanceOf(TextBlock.class, recovered.getContent().get(0)).getText());

        AtomicInteger nonRetryAttempts = new AtomicInteger();
        GeminiInteractionsChatModel noRetryModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        GenerateOptions.builder().executionConfig(fastRetryConfig).build(),
                        null,
                        req -> {
                            nonRetryAttempts.incrementAndGet();
                            throw new ApiException(400, "INVALID_ARGUMENT", "bad request");
                        });

        StepVerifier.create(noRetryModel.stream(List.of(userMsg("bad")), List.of(), null))
                .expectError(GeminiInteractionsModelException.class)
                .verify();
        assertEquals(1, nonRetryAttempts.get());

        // Custom ExecutionConfig.retryOn must override moduleRetryOn
        AtomicInteger customRetryAttempts = new AtomicInteger();
        ExecutionConfig customRetryConfig =
                ExecutionConfig.builder()
                        .maxAttempts(2)
                        .initialBackoff(Duration.ofMillis(5))
                        .maxBackoff(Duration.ofMillis(10))
                        .retryOn(t -> true)
                        .build();
        GeminiInteractionsChatModel customRetryModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        GenerateOptions.builder().executionConfig(customRetryConfig).build(),
                        null,
                        req -> {
                            if (customRetryAttempts.incrementAndGet() == 1) {
                                throw new CreateInteractionServerError(
                                        400,
                                        new byte[0],
                                        rawHttpResponse(400, "{}"),
                                        new CreateInteractionServerError.Data(
                                                new Error("invalid_argument", "fail once")),
                                        null);
                            }
                            return unaryResponse(
                                    Interaction.builder()
                                            .id("ix_custom")
                                            .status(InteractionStatus.COMPLETED)
                                            .outputText("custom-ok")
                                            .build());
                        });
        assertNotNull(
                customRetryModel.stream(List.of(userMsg("custom")), List.of(), null).blockLast());
        assertEquals(2, customRetryAttempts.get());

        // Fail-fast additionalBodyParams must never invoke executor or retry
        AtomicInteger failFastCalls = new AtomicInteger();
        GeminiInteractionsChatModel guardModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        GenerateOptions.builder().executionConfig(fastRetryConfig).build(),
                        null,
                        req -> {
                            failFastCalls.incrementAndGet();
                            return null;
                        });
        StepVerifier.create(
                        guardModel.stream(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder()
                                        .additionalBodyParams(Map.of("store", true))
                                        .build()))
                .expectError(GeminiInteractionsModelException.class)
                .verify();
        assertEquals(0, failFastCalls.get());
    }

    @Test
    void testTimeoutAndCancellationCloseEventStream() throws Exception {
        ExecutionConfig timeoutCfg =
                ExecutionConfig.builder().timeout(Duration.ofMillis(50)).maxAttempts(1).build();
        GeminiInteractionsChatModel slowModel =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        false,
                        GenerateOptions.builder().executionConfig(timeoutCfg).build(),
                        null,
                        req -> {
                            try {
                                Thread.sleep(250);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            return unaryResponse(
                                    Interaction.builder()
                                            .status(InteractionStatus.COMPLETED)
                                            .outputText("late")
                                            .build());
                        });

        StepVerifier.create(slowModel.stream(List.of(userMsg("slow")), List.of(), null))
                .expectError()
                .verify();

        EventStream<InteractionSSEStreamEvent> stream =
                sseStream(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("c1").build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("c2").build())
                                .build());
        GeminiInteractionsChatModel cancellableModel =
                new GeminiInteractionsChatModel(
                        "key", null, MODEL, true, null, null, req -> streamResponse(stream));

        StepVerifier.create(cancellableModel.stream(List.of(userMsg("cancel")), List.of(), null))
                .expectNextCount(1)
                .thenCancel()
                .verify();
        assertTrue(stream.isClosed());
    }

    @Test
    void testPrematureEofRetriesBeforeVisibleContent() {
        EventStream<InteractionSSEStreamEvent> emptyStream = sseStream();
        EventStream<InteractionSSEStreamEvent> completeStream =
                sseStream(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("recovered").build())
                                .build(),
                        StepStop.builder().index(0).build(),
                        InteractionCompletedEvent.builder()
                                .interaction(
                                        InteractionSseEventInteraction.builder()
                                                .id("ix_recovered")
                                                .status(
                                                        InteractionSseEventInteractionStatus
                                                                .COMPLETED)
                                                .build())
                                .build());
        AtomicInteger attempts = new AtomicInteger();
        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        streamingRetryOptions(),
                        null,
                        req ->
                                streamResponse(
                                        attempts.incrementAndGet() == 1
                                                ? emptyStream
                                                : completeStream));

        StepVerifier.create(model.stream(List.of(userMsg("retry")), List.of(), null))
                .expectNextMatches(
                        chunk ->
                                chunk.getContent().get(0) instanceof TextBlock text
                                        && "recovered".equals(text.getText()))
                .expectNextMatches(chunk -> "completed".equals(chunk.getFinishReason()))
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertEquals(2, attempts.get());
        assertTrue(emptyStream.isClosed());
    }

    @Test
    void testPrematureEofDoesNotRetryAfterVisibleContent() {
        EventStream<InteractionSSEStreamEvent> partialStream =
                sseStream(
                        StepStart.builder()
                                .index(0)
                                .step(ModelOutputStep.builder().build())
                                .build(),
                        StepDelta.builder()
                                .index(0)
                                .delta(TextDelta.builder().text("partial").build())
                                .build());
        AtomicInteger attempts = new AtomicInteger();
        GeminiInteractionsChatModel model =
                new GeminiInteractionsChatModel(
                        "key",
                        null,
                        MODEL,
                        true,
                        streamingRetryOptions(),
                        null,
                        req -> {
                            attempts.incrementAndGet();
                            return streamResponse(partialStream);
                        });

        StepVerifier.create(model.stream(List.of(userMsg("partial")), List.of(), null))
                .expectNextMatches(
                        chunk ->
                                chunk.getContent().get(0) instanceof TextBlock text
                                        && "partial".equals(text.getText()))
                .expectErrorSatisfies(
                        error -> {
                            GeminiInteractionsModelException ex =
                                    assertInstanceOf(GeminiInteractionsModelException.class, error);
                            assertTrue(ex.isRetryable());
                            assertInstanceOf(EOFException.class, ex.getCause());
                        })
                .verify(Duration.ofSeconds(5));
        assertEquals(1, attempts.get());
    }

    private static GenerateOptions streamingRetryOptions() {
        return GenerateOptions.builder()
                .executionConfig(
                        ExecutionConfig.builder()
                                .maxAttempts(2)
                                .initialBackoff(Duration.ofMillis(5))
                                .maxBackoff(Duration.ofMillis(10))
                                .build())
                .build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static CreateInteractionResponse unaryResponse(Interaction interaction) {
        return CreateInteractionResponse.builder()
                .statusCode(200)
                .contentType("application/json")
                .rawResponse(rawHttpResponse(200, "{}"))
                .interaction(interaction)
                .build();
    }

    private static CreateInteractionResponse streamResponse(
            EventStream<InteractionSSEStreamEvent> events) {
        return CreateInteractionResponse.builder()
                .statusCode(200)
                .contentType("text/event-stream")
                .rawResponse(rawHttpResponse(200, ""))
                .build()
                .withEvents(events);
    }

    private static EventStream<InteractionSSEStreamEvent> sseStream(InteractionSSEEvent... events) {
        try {
            StringBuilder sse = new StringBuilder();
            for (InteractionSSEEvent event : events) {
                sse.append("data: ")
                        .append(JSON.getMapper().writeValueAsString(event))
                        .append("\n\n");
            }
            return new EventStream<>(
                    new ByteArrayInputStream(sse.toString().getBytes(StandardCharsets.UTF_8)),
                    new TypeReference<>() {},
                    JSON.getMapper(),
                    Optional.empty());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<InputStream> rawHttpResponse(int code, String body) {
        return new HttpResponse<>(
                HttpRequest.builder()
                        .method("POST")
                        .uri(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1/interactions"))
                        .build(),
                code,
                Headers.EMPTY,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
