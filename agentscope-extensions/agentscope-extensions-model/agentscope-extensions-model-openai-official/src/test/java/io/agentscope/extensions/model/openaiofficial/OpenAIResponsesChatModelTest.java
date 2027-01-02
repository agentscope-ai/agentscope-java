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
package io.agentscope.extensions.model.openaiofficial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openai.client.OpenAIClient;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseIncludable;
import com.openai.models.responses.ResponseInputFile;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.models.responses.Tool;
import com.openai.models.responses.WebSearchTool;
import com.openai.services.blocking.ResponseService;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.openaiofficial.tool.OpenAIServerTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class OpenAIResponsesChatModelTest {

    private static final String API_KEY = "test-key";
    private static final String MODEL_NAME = "gpt-4o";

    private static TextBlock text(String t) {
        return TextBlock.builder().text(t).build();
    }

    private static List<Msg> simpleMessages() {
        return List.of(UserMessage.builder().content(text("Hello")).build());
    }

    private static GenerateOptions configuredOptions(boolean stream) {
        return configuredOptions(stream, API_KEY, null);
    }

    private static GenerateOptions configuredOptions(
            boolean stream, String apiKey, String baseUrl) {
        GenerateOptions base =
                GenerateOptions.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .modelName(MODEL_NAME)
                        .stream(stream)
                        .build();
        base = ModelUtils.ensureDefaultExecutionConfig(base);
        ExecutionConfig moduleRetry =
                ExecutionConfig.builder().retryOn(OpenAIResponsesChatModel.moduleRetryOn()).build();
        ExecutionConfig mergedExec =
                ExecutionConfig.mergeConfigs(moduleRetry, base.getExecutionConfig());
        GenerateOptions execOverride =
                GenerateOptions.builder().executionConfig(mergedExec).build();
        return GenerateOptions.mergeOptions(execOverride, base);
    }

    private static OpenAIResponsesChatModel createModel(OpenAIClient client, boolean stream) {
        return createModel(client, stream, API_KEY, null);
    }

    private static OpenAIResponsesChatModel createModel(
            OpenAIClient client, boolean stream, String apiKey, String baseUrl) {
        return createModel(client, stream, apiKey, baseUrl, null);
    }

    private static OpenAIResponsesChatModel createModel(
            OpenAIClient client,
            boolean stream,
            String apiKey,
            String baseUrl,
            List<OpenAIServerTool> serverTools) {
        GenerateOptions options = configuredOptions(stream, apiKey, baseUrl);
        OpenAIResponsesChatModel model =
                new OpenAIResponsesChatModel(
                        client, options, apiKey, baseUrl, null, null, null, serverTools);
        model.applyNativeStructuredOutputDefaults();
        return model;
    }

    private static OpenAIClient mockClientWithResponseService() {
        OpenAIClient client = mock(OpenAIClient.class);
        ResponseService responseService = mock(ResponseService.class);
        when(client.responses()).thenReturn(responseService);
        return client;
    }

    @Test
    void supportsSpecificToolChoice() {
        OpenAIResponsesChatModel model = createModel(mockClientWithResponseService(), false);

        assertTrue(model.supportsToolChoiceSpecific());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void localDocumentsAreMappedOffEventLoopForBothResponseModes(
            boolean stream, @TempDir Path directory) throws Exception {
        Path path = directory.resolve("report.pdf");
        Files.writeString(path, "abc");
        URLSource source =
                new URLSource(path.toUri().toString()) {
                    @Override
                    public String getUrl() {
                        assertFalse(
                                Schedulers.isInNonBlockingThread(),
                                "Local documents must not be read on an event loop");
                        return super.getUrl();
                    }
                };
        List<Msg> messages =
                List.of(
                        UserMessage.builder()
                                .content(
                                        DocumentBlock.builder()
                                                .source(source)
                                                .mimeType("application/pdf")
                                                .build())
                                .build());
        OpenAIClient client = mockClientWithResponseService();
        ResponseService service = client.responses();
        if (stream) {
            StreamResponse<ResponseStreamEvent> response =
                    TestSdkFixtures.streamOf(
                            List.of(
                                    TestSdkFixtures.completedEvent(
                                            TestSdkFixtures.textResponse("ok"))));
            when(service.createStreaming(any(ResponseCreateParams.class))).thenReturn(response);
        } else {
            when(service.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("ok"));
        }
        OpenAIResponsesChatModel model = createModel(client, stream);
        Scheduler eventLoop = Schedulers.newSingle("document-input-caller");
        try {
            List<ChatResponse> results =
                    Flux.defer(() -> model.stream(messages, null, null))
                            .subscribeOn(eventLoop)
                            .collectList()
                            .block(Duration.ofSeconds(10));
            assertNotNull(results);
            assertFalse(results.isEmpty());
        } finally {
            eventLoop.dispose();
        }
        ArgumentCaptor<ResponseCreateParams> captor =
                ArgumentCaptor.forClass(ResponseCreateParams.class);
        if (stream) {
            verify(service).createStreaming(captor.capture());
        } else {
            verify(service).create(captor.capture());
        }
        ResponseInputFile file =
                captor.getValue()
                        .input()
                        .orElseThrow()
                        .asResponse()
                        .get(0)
                        .asEasyInputMessage()
                        .contentOrThrow()
                        .asResponseInputMessageContentList()
                        .get(0)
                        .asInputFile();
        assertEquals("report.pdf", file.filename().orElseThrow());
        assertEquals("data:application/pdf;base64,YWJj", file.fileData().orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void localDocumentReadErrorsFollowTheConfiguredRetryPolicy(
            boolean stream, @TempDir Path directory) {
        AtomicInteger attempts = new AtomicInteger();
        URLSource source =
                new URLSource(directory.resolve("missing.pdf").toString()) {
                    @Override
                    public String getUrl() {
                        attempts.incrementAndGet();
                        return super.getUrl();
                    }
                };
        List<Msg> messages =
                List.of(
                        UserMessage.builder()
                                .content(
                                        DocumentBlock.builder()
                                                .source(source)
                                                .mimeType("application/pdf")
                                                .build())
                                .build());
        OpenAIClient client = mockClientWithResponseService();
        ResponseService service = client.responses();
        OpenAIResponsesChatModel model = createModel(client, stream);
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(3)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .maxBackoff(Duration.ofMillis(1))
                                        .build())
                        .build();

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                model.stream(messages, null, options)
                                        .blockLast(Duration.ofSeconds(10)));

        assertTrue(Exceptions.isRetryExhausted(error));
        assertTrue(error.getCause() instanceof OpenAIOfficialModelException);
        assertTrue(error.getCause().getCause() instanceof java.io.IOException);
        assertEquals(3, attempts.get());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void documentPreparationTimeoutIsRetriedAndInterruptsEachAttempt(
            boolean stream, @TempDir Path directory) throws Exception {
        Path path = directory.resolve("report.pdf");
        Files.writeString(path, "abc");
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        URLSource source =
                new URLSource(path.toString()) {
                    @Override
                    public String getUrl() {
                        attempts.incrementAndGet();
                        started.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            interrupted.countDown();
                            Thread.currentThread().interrupt();
                        }
                        return super.getUrl();
                    }
                };
        List<Msg> messages =
                List.of(
                        UserMessage.builder()
                                .content(DocumentBlock.builder().source(source).build())
                                .build());
        OpenAIClient client = mockClientWithResponseService();
        ResponseService service = client.responses();
        OpenAIResponsesChatModel model = createModel(client, stream);
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        // Allow time for the scheduler hand-off before testing
                                        // interruption of each preparation attempt.
                                        .timeout(Duration.ofSeconds(1))
                                        .maxAttempts(3)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .build())
                        .build();
        try {
            RuntimeException error =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    model.stream(messages, null, options)
                                            .blockLast(Duration.ofSeconds(10)));
            assertTrue(Exceptions.isRetryExhausted(error));
            assertTrue(error.getCause() instanceof ModelException);
            assertTrue(error.getCause().getCause() instanceof TimeoutException);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            assertEquals(3, attempts.get());
            verifyNoInteractions(service);
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void providerRetriesRepeatDocumentPreparation(boolean stream) {
        AtomicInteger mappings = new AtomicInteger();
        URLSource source =
                new URLSource("https://example.invalid/report.pdf") {
                    @Override
                    public String getUrl() {
                        mappings.incrementAndGet();
                        return super.getUrl();
                    }
                };
        List<Msg> messages =
                List.of(
                        UserMessage.builder()
                                .content(DocumentBlock.builder().source(source).build())
                                .build());
        OpenAIClient client = mockClientWithResponseService();
        ResponseService service = client.responses();
        if (stream) {
            when(service.createStreaming(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.rateLimit("retry"))
                    .thenReturn(
                            TestSdkFixtures.streamOf(
                                    List.of(
                                            TestSdkFixtures.completedEvent(
                                                    TestSdkFixtures.textResponse("ok")))));
        } else {
            when(service.create(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.rateLimit("retry"))
                    .thenReturn(TestSdkFixtures.textResponse("ok"));
        }
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .timeout(Duration.ofSeconds(2))
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(200))
                                        .maxBackoff(Duration.ofMillis(200))
                                        .build())
                        .build();
        List<ChatResponse> results =
                createModel(client, stream).stream(messages, null, options)
                        .collectList()
                        .block(Duration.ofSeconds(5));
        assertNotNull(results);
        assertFalse(results.isEmpty());
        assertEquals(2, mappings.get());
        if (stream) {
            verify(service, times(2)).createStreaming(any(ResponseCreateParams.class));
        } else {
            verify(service, times(2)).create(any(ResponseCreateParams.class));
        }
    }

    @Nested
    class NonStreaming {

        @Test
        void nonStreamingEndToEnd() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("Hello world"));

            OpenAIResponsesChatModel model = createModel(client, false);
            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, null).collectList().block();

            assertNotNull(results);
            assertEquals(1, results.size());
            boolean hasText =
                    results.get(0).getContent().stream()
                            .anyMatch(
                                    b ->
                                            b instanceof TextBlock tb
                                                    && tb.getText().contains("Hello"));
            assertTrue(hasText);
        }

        @Test
        void connectionFieldMismatchApiKeyFailsFast() {
            OpenAIClient client = mockClientWithResponseService();
            OpenAIResponsesChatModel model = createModel(client, false, API_KEY, null);

            GenerateOptions perCall = GenerateOptions.builder().apiKey("different-key").build();

            assertThrows(
                    OpenAIOfficialModelException.class,
                    () -> model.stream(simpleMessages(), null, perCall).collectList().block());
        }

        @Test
        void connectionFieldMismatchBaseUrlFailsFast() {
            OpenAIClient client = mockClientWithResponseService();
            OpenAIResponsesChatModel model = createModel(client, false, API_KEY, null);

            GenerateOptions perCall =
                    GenerateOptions.builder().baseUrl("https://custom.example.com").build();

            assertThrows(
                    OpenAIOfficialModelException.class,
                    () -> model.stream(simpleMessages(), null, perCall).collectList().block());
        }

        @Test
        void perCallNullApiKeyDoesNotFailFast() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("Hello world"));

            OpenAIResponsesChatModel model = createModel(client, false, API_KEY, null);

            // per-call options with null apiKey — should fall back to configured, no fail-fast
            GenerateOptions perCall = GenerateOptions.builder().build();

            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, perCall).collectList().block();

            assertNotNull(results);
            assertEquals(1, results.size());
        }

        @Test
        void perCallNullBaseUrlDoesNotFailFast() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("Hello world"));

            OpenAIResponsesChatModel model =
                    createModel(client, false, API_KEY, "https://configured.example.com");

            // per-call options with null baseUrl — should fall back to configured, no fail-fast
            GenerateOptions perCall = GenerateOptions.builder().build();

            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, perCall).collectList().block();

            assertNotNull(results);
            assertEquals(1, results.size());
        }

        @Test
        void perCallBlankApiKeyDoesNotFailFast() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("Hello world"));

            OpenAIResponsesChatModel model = createModel(client, false, API_KEY, null);

            // blank apiKey should be treated as "not set", not as an override
            GenerateOptions perCall = GenerateOptions.builder().apiKey("   ").build();

            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, perCall).collectList().block();

            assertNotNull(results);
            assertEquals(1, results.size());
        }

        @Test
        void perCallBlankBaseUrlDoesNotFailFast() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("Hello world"));

            OpenAIResponsesChatModel model =
                    createModel(client, false, API_KEY, "https://configured.example.com");

            // blank baseUrl should be treated as "not set", not as an override
            GenerateOptions perCall = GenerateOptions.builder().baseUrl("  ").build();

            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, perCall).collectList().block();

            assertNotNull(results);
            assertEquals(1, results.size());
        }

        @Test
        void builderServerToolsAreSentOnEveryRequest() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("ok"));

            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofWebSearch(
                                    WebSearchTool.builder()
                                            .type(WebSearchTool.Type.WEB_SEARCH)
                                            .build()));
            OpenAIResponsesChatModel model =
                    createModel(client, false, API_KEY, null, List.of(serverTool));

            model.stream(simpleMessages(), null, null).collectList().block();

            ArgumentCaptor<ResponseCreateParams> captor =
                    ArgumentCaptor.forClass(ResponseCreateParams.class);
            verify(svc).create(captor.capture());
            ResponseCreateParams params = captor.getValue();
            assertEquals(1, params.tools().orElseThrow().size());
            assertTrue(params.tools().orElseThrow().get(0).isWebSearch());
            assertTrue(
                    params.include()
                            .orElseThrow()
                            .contains(ResponseIncludable.WEB_SEARCH_CALL_RESULTS));
        }
    }

    @Nested
    class Streaming {

        @Test
        void streamingEndToEnd() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            List<ResponseStreamEvent> events =
                    List.of(
                            TestSdkFixtures.textDeltaEvent("Hello", "msg_1"),
                            TestSdkFixtures.completedEvent(TestSdkFixtures.textResponse("Hello")));
            when(svc.createStreaming(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.streamOf(events));

            OpenAIResponsesChatModel model = createModel(client, true);
            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, null).collectList().block();

            assertNotNull(results);
            assertFalse(results.isEmpty());
            boolean hasText =
                    results.stream()
                            .flatMap(r -> r.getContent().stream())
                            .anyMatch(
                                    b ->
                                            b instanceof TextBlock tb
                                                    && tb.getText().contains("Hello"));
            assertTrue(hasText);
        }
    }

    @Nested
    class ErrorTranslation {

        @Test
        void nonStreamingSdkErrorTranslated() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.badRequest("Invalid request"));

            OpenAIResponsesChatModel model = createModel(client, false);

            OpenAIOfficialModelException ex =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () -> model.stream(simpleMessages(), null, null).collectList().block());
            assertEquals(400, ex.getStatusCode());
            assertEquals(OpenAIOfficialConstants.PROVIDER_ID, ex.getProvider());
        }

        @Test
        void streamingSdkErrorTranslated() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.createStreaming(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.badRequest("Invalid request"));

            OpenAIResponsesChatModel model = createModel(client, true);

            OpenAIOfficialModelException ex =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () -> model.stream(simpleMessages(), null, null).collectList().block());
            assertEquals(400, ex.getStatusCode());
        }
    }

    @Nested
    class StreamDefault {

        @Test
        void builderDefaultStreamIsTrue() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            List<ResponseStreamEvent> events =
                    List.of(TestSdkFixtures.completedEvent(TestSdkFixtures.textResponse("ok")));
            when(svc.createStreaming(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.streamOf(events));

            GenerateOptions options = configuredOptions(true);
            OpenAIResponsesChatModel model =
                    new OpenAIResponsesChatModel(
                            client, options, API_KEY, null, null, null, null, null);
            model.applyNativeStructuredOutputDefaults();

            model.stream(simpleMessages(), null, null).collectList().block();

            verify(svc).createStreaming(any(ResponseCreateParams.class));
        }

        @Test
        void allowedToolsPropagatesAndRejectsUnknownBeforeSdkCall() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenReturn(TestSdkFixtures.textResponse("ok"));

            var tools =
                    List.of(
                            ToolSchema.builder().name("a").description("first").build(),
                            ToolSchema.builder().name("b").description("second").build());
            GenerateOptions defaults =
                    GenerateOptions.builder().apiKey(API_KEY).modelName(MODEL_NAME).stream(false)
                            .toolChoice(new ToolChoice.Auto(List.of("b")))
                            .build();
            OpenAIResponsesChatModel model =
                    new OpenAIResponsesChatModel(
                            client, defaults, API_KEY, null, null, null, null, null);

            model.stream(simpleMessages(), tools, null).collectList().block();
            ArgumentCaptor<ResponseCreateParams> captor =
                    ArgumentCaptor.forClass(ResponseCreateParams.class);
            verify(svc).create(captor.capture());
            assertEquals(2, captor.getValue().tools().orElseThrow().size());
            assertTrue(captor.getValue().toolChoice().orElseThrow().isAllowed());

            // Valid per-call override replaces default subset and mode.
            GenerateOptions perCallSubset =
                    GenerateOptions.builder()
                            .toolChoice(new ToolChoice.Required(List.of("a")))
                            .build();
            model.stream(simpleMessages(), tools, perCallSubset).collectList().block();
            verify(svc, times(2)).create(captor.capture());
            assertTrue(captor.getValue().toolChoice().orElseThrow().isAllowed());
            assertEquals(
                    "required",
                    captor.getValue()
                            .toolChoice()
                            .orElseThrow()
                            .asAllowed()
                            .mode()
                            .orElseThrow()
                            .asString());

            // Per-call unrestricted choice clears default allowed_tools back to plain auto.
            GenerateOptions unrestricted =
                    GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build();
            model.stream(simpleMessages(), tools, unrestricted).collectList().block();
            verify(svc, times(3)).create(captor.capture());
            assertTrue(captor.getValue().toolChoice().orElseThrow().isOptions());

            GenerateOptions invalid =
                    GenerateOptions.builder()
                            .toolChoice(new ToolChoice.Required(List.of("missing")))
                            .build();
            StepVerifier.create(model.stream(simpleMessages(), tools, invalid))
                    .expectError(IllegalArgumentException.class)
                    .verify();
            verify(svc, times(3)).create(any(ResponseCreateParams.class));
        }
    }

    @Nested
    class RetryOnPredicate {

        @Test
        void statusCode400NotRetryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.badRequest("bad"), MODEL_NAME, 400);
            assertFalse(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void statusCode429Retryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.rateLimit("rate"), MODEL_NAME, 429);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void statusCode500Retryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.internalServer(500, "server"), MODEL_NAME, 500);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void statusCode408Retryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err",
                            TestSdkFixtures.unexpectedStatusCode(408, "conflict"),
                            MODEL_NAME,
                            408);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void openAiIoExceptionRetryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.ioException("io"), MODEL_NAME);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void openAiRetryableExceptionRetryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.retryableException("retryable"), MODEL_NAME);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void timeoutExceptionRetryable() {
            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.timeoutException("timeout"), MODEL_NAME);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void reactorTimeoutModelExceptionRetryable() {
            ModelException ex =
                    new ModelException(
                            "Model request timeout",
                            new TimeoutException("Model request timeout after PT5M"),
                            MODEL_NAME,
                            "openai-official");
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void xShouldRetryTrueForcesRetryable() {
            OpenAIServiceException mockSvc = mock(OpenAIServiceException.class);
            when(mockSvc.statusCode()).thenReturn(400);
            when(mockSvc.headers()).thenReturn(TestSdkFixtures.headersWithShouldRetry("true"));

            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException("err", mockSvc, MODEL_NAME, 400);
            assertTrue(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void xShouldRetryFalseForcesNotRetryable() {
            OpenAIServiceException mockSvc = mock(OpenAIServiceException.class);
            when(mockSvc.statusCode()).thenReturn(500);
            when(mockSvc.headers()).thenReturn(TestSdkFixtures.headersWithShouldRetry("false"));

            OpenAIOfficialModelException ex =
                    new OpenAIOfficialModelException("err", mockSvc, MODEL_NAME, 500);
            assertFalse(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }

        @Test
        void plainModelExceptionNotRetryable() {
            OpenAIOfficialModelException ex = new OpenAIOfficialModelException("validation error");
            assertFalse(OpenAIResponsesChatModel.moduleRetryOn().test(ex));
        }
    }

    @Nested
    class RetryOnInjection {

        @Test
        void moduleRetryOnInjectedWhenUserDoesNotProvideCustom() {
            OpenAIResponsesChatModel model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .build();

            GenerateOptions configured = model.getConfiguredOptions();
            assertNotNull(configured);
            ExecutionConfig execConfig = configured.getExecutionConfig();
            assertNotNull(execConfig);
            Predicate<Throwable> injectedRetryOn = execConfig.getRetryOn();
            assertNotNull(injectedRetryOn);

            // The injected retryOn should behave identically to moduleRetryOn()
            Predicate<Throwable> expected = OpenAIResponsesChatModel.moduleRetryOn();

            // Retryable: 429
            OpenAIOfficialModelException retryable =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.rateLimit("rate"), MODEL_NAME, 429);
            assertTrue(injectedRetryOn.test(retryable));
            assertEquals(expected.test(retryable), injectedRetryOn.test(retryable));

            // Non-retryable: 400
            OpenAIOfficialModelException nonRetryable =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.badRequest("bad"), MODEL_NAME, 400);
            assertFalse(injectedRetryOn.test(nonRetryable));
            assertEquals(expected.test(nonRetryable), injectedRetryOn.test(nonRetryable));
        }

        @Test
        void userProvidedRetryOnRespected() {
            Predicate<Throwable> customRetryOn = e -> false;

            GenerateOptions userOptions =
                    GenerateOptions.builder()
                            .executionConfig(
                                    ExecutionConfig.builder().retryOn(customRetryOn).build())
                            .build();

            OpenAIResponsesChatModel model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey("test-key")
                            .modelName(MODEL_NAME)
                            .generateOptions(userOptions)
                            .build();

            GenerateOptions configured = model.getConfiguredOptions();
            assertNotNull(configured);
            ExecutionConfig execConfig = configured.getExecutionConfig();
            assertNotNull(execConfig);

            // The user's retryOn should be retained, not overridden by module retryOn
            assertSame(customRetryOn, execConfig.getRetryOn());

            // Behavioral verification: custom retryOn always returns false,
            // even for errors that the module retryOn would classify as retryable
            OpenAIOfficialModelException retryable =
                    new OpenAIOfficialModelException(
                            "err", TestSdkFixtures.rateLimit("rate"), MODEL_NAME, 429);
            assertFalse(execConfig.getRetryOn().test(retryable));
        }
    }

    // ── Module-level config ─────────────────────────────────────────

    @Nested
    class ModuleLevelConfig {

        @Test
        void nativeStructuredOutputAlwaysTrue() {
            OpenAIClient client = mockClientWithResponseService();
            OpenAIResponsesChatModel model = createModel(client, false);
            assertTrue(model.supportsNativeStructuredOutput());
        }

        @Test
        void nativeStructuredOutputWithToolsAlwaysTrue() {
            OpenAIClient client = mockClientWithResponseService();
            OpenAIResponsesChatModel model = createModel(client, false);
            assertTrue(model.supportsNativeStructuredOutputWithTools());
        }

        @Test
        void contextWindowSizeFromBuilderOverridesLookup() {
            OpenAIResponsesChatModel model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey(API_KEY)
                            .modelName(MODEL_NAME)
                            .contextWindowSize(12345)
                            .build();
            assertEquals(12345, model.getContextWindowSize());
        }

        @Test
        void contextWindowSizeFallsBackToLookup() {
            OpenAIResponsesChatModel model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey(API_KEY)
                            .modelName(MODEL_NAME)
                            .build();
            int expected =
                    io.agentscope.core.model.ModelContextWindows.resolve(
                            MODEL_NAME, io.agentscope.core.model.ModelContextWindows.OPENAI);
            assertEquals(expected, model.getContextWindowSize());
        }
    }

    // ── Builder boundary ─────────────────────────────────────────────

    @Nested
    class BuilderBoundary {

        @Test
        void builderDoesNotExposeClientMethod() {
            boolean found = false;
            for (java.lang.reflect.Method m :
                    OpenAIResponsesChatModel.Builder.class.getDeclaredMethods()) {
                if (m.getName().equals("client")) {
                    found = true;
                    break;
                }
            }
            assertFalse(found, "Builder should not expose client() method");
        }

        @Test
        void builderExposesProxyMethod() {
            boolean found = false;
            for (java.lang.reflect.Method m :
                    OpenAIResponsesChatModel.Builder.class.getDeclaredMethods()) {
                if (m.getName().equals("proxy")) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "Builder should expose proxy() method");
        }

        @Test
        void builderAcceptsProxyConfig() {
            OpenAIResponsesChatModel model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey(API_KEY)
                            .modelName(MODEL_NAME)
                            .proxy(ProxyConfig.http("proxy.example.com", 8080))
                            .build();
            assertNotNull(model);
        }

        @Test
        void builderExposesFormatterMethod() {
            boolean found = false;
            for (java.lang.reflect.Method m :
                    OpenAIResponsesChatModel.Builder.class.getDeclaredMethods()) {
                if (m.getName().equals("formatter")) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "Builder should expose formatter() method");
        }

        @Test
        void builderDoesNotExposeEndpointPathMethod() {
            boolean found = false;
            for (java.lang.reflect.Method m :
                    OpenAIResponsesChatModel.Builder.class.getDeclaredMethods()) {
                if (m.getName().equals("endpointPath")) {
                    found = true;
                    break;
                }
            }
            assertFalse(found, "Builder should not expose endpointPath() method");
        }

        @Test
        void builderDoesNotExposeHttpTransportMethod() {
            boolean found = false;
            for (java.lang.reflect.Method m :
                    OpenAIResponsesChatModel.Builder.class.getDeclaredMethods()) {
                if (m.getName().equals("httpTransport")) {
                    found = true;
                    break;
                }
            }
            assertFalse(found, "Builder should not expose httpTransport() method");
        }
    }

    // ── Retry and cancel ────────────────────────────────────────────

    @Nested
    class RetryAndCancel {

        @Test
        void streamCancelClosesSdkStream() throws Exception {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();

            CountDownLatch eventLatch = new CountDownLatch(1);
            CountDownLatch closeLatch = new CountDownLatch(1);

            StreamResponse<ResponseStreamEvent> streamResponse =
                    new StreamResponse<ResponseStreamEvent>() {
                        @Override
                        public Stream<ResponseStreamEvent> stream() {
                            return Stream.generate(
                                    () -> {
                                        eventLatch.countDown();
                                        try {
                                            Thread.sleep(100);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                        return TestSdkFixtures.textDeltaEvent("x", "msg_1");
                                    });
                        }

                        @Override
                        public void close() {
                            closeLatch.countDown();
                        }
                    };
            when(svc.createStreaming(any(ResponseCreateParams.class))).thenReturn(streamResponse);

            OpenAIResponsesChatModel model = createModel(client, true);
            Disposable disposable = model.stream(simpleMessages(), null, null).subscribe();
            assertTrue(eventLatch.await(5, TimeUnit.SECONDS), "Stream should emit events");
            disposable.dispose();
            assertTrue(
                    closeLatch.await(2, TimeUnit.SECONDS),
                    "StreamResponse should be closed on cancel");
        }

        @Test
        void streamThrowsInAssembleClosesSdkStream() throws Exception {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();

            CountDownLatch closeLatch = new CountDownLatch(1);

            StreamResponse<ResponseStreamEvent> streamResponse =
                    new StreamResponse<ResponseStreamEvent>() {
                        @Override
                        public Stream<ResponseStreamEvent> stream() {
                            throw new RuntimeException("stream() initialization failed");
                        }

                        @Override
                        public void close() {
                            closeLatch.countDown();
                        }
                    };
            when(svc.createStreaming(any(ResponseCreateParams.class))).thenReturn(streamResponse);

            OpenAIResponsesChatModel model = createModel(client, true);
            model.stream(simpleMessages(), null, null).subscribe(chunk -> {}, error -> {});

            assertTrue(
                    closeLatch.await(5, TimeUnit.SECONDS),
                    "StreamResponse should be closed when assemble throws before"
                            + " doFinally is attached");
        }

        @Test
        void retryableErrorRetriedViaRetryWhen() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.rateLimit("rate limited"))
                    .thenReturn(TestSdkFixtures.textResponse("success"));

            OpenAIResponsesChatModel model = createModel(client, false);
            List<ChatResponse> results =
                    model.stream(simpleMessages(), null, null).collectList().block();

            assertNotNull(results);
            verify(svc, times(2)).create(any(ResponseCreateParams.class));
        }

        @Test
        void nonRetryableErrorNotRetried() {
            OpenAIClient client = mockClientWithResponseService();
            ResponseService svc = client.responses();
            when(svc.create(any(ResponseCreateParams.class)))
                    .thenThrow(TestSdkFixtures.badRequest("bad request"));

            OpenAIResponsesChatModel model = createModel(client, false);
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () -> model.stream(simpleMessages(), null, null).collectList().block());
            verify(svc, times(1)).create(any(ResponseCreateParams.class));
        }
    }
}
