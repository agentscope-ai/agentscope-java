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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.search.ToolSearchMiddleware;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.compat.glm.GLMFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Integration tests for OpenAIChatModel.
 *
 * <p>These tests use MockWebServer to simulate OpenAI API responses and verify:
 * <ul>
 *   <li>Non-streaming chat completion</li>
 *   <li>Streaming chat completion</li>
 *   <li>Tool calling support</li>
 *   <li>Error handling</li>
 *   <li>Options application</li>
 * </ul>
 */
@Tag("integration")
@DisplayName("OpenAIChatModel Integration Tests")
class OpenAIChatModelTest {

    private MockWebServer mockServer;
    private OpenAIChatModel model;
    private HttpTransport transport;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();

        String baseUrl = mockServer.url("/").toString();
        // Remove trailing slash
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }

        transport = HttpTransportFactory.getDefault();
        model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .baseUrl(baseUrl)
                        .formatter(new OpenAIChatFormatter())
                        .httpTransport(transport)
                        .build();
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
        // Stateless model doesn't need close()
    }

    @Test
    @DisplayName("Default builder enables native structured output")
    void testNativeStructuredOutputDefaultTrue() {
        OpenAIChatModel m = OpenAIChatModel.builder().apiKey("k").modelName("gpt-4").build();
        assertTrue(m.supportsNativeStructuredOutput());
    }

    @Test
    @DisplayName("Generic OpenAI builder does not assume specific tool_choice support")
    void testSupportsToolChoiceSpecificDefaultFalse() {
        OpenAIChatModel m = OpenAIChatModel.builder().apiKey("k").modelName("gpt-4").build();

        assertFalse(m.supportsToolChoiceSpecific());
    }

    @Test
    @DisplayName("Builder can disable native structured output for compatible gateways")
    void testNativeStructuredOutputDisabled() {
        OpenAIChatModel m =
                OpenAIChatModel.builder()
                        .apiKey("k")
                        .modelName("gpt-4")
                        .nativeStructuredOutput(false)
                        .build();
        assertFalse(m.supportsNativeStructuredOutput());
    }

    @Test
    @DisplayName("Should make non-streaming call successfully")
    void testNonStreamingCall() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Hello! How can I help you?"
                        },
                        "finish_reason": "stop"
                    }],
                    "usage": {
                        "prompt_tokens": 10,
                        "completion_tokens": 20,
                        "total_tokens": 30
                    }
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        StepVerifier.create(model.stream(messages, null, null))
                .assertNext(
                        response -> {
                            assertNotNull(response);
                            assertNotNull(response.getContent());
                            assertEquals(
                                    "Hello! How can I help you?",
                                    ((TextBlock) response.getContent().get(0)).getText());
                            assertNotNull(response.getUsage());
                            assertEquals(10, response.getUsage().getInputTokens());
                            assertEquals(20, response.getUsage().getOutputTokens());
                        })
                .verifyComplete();

        // Verify request
        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("POST", request.getMethod());
        assertEquals("/v1/chat/completions", request.getPath());
        assertTrue(request.getHeader("Authorization").contains("Bearer test-api-key"));
    }

    @Test
    @DisplayName("Should handle streaming call")
    void testStreamingCall() {
        // Create streaming model
        OpenAIChatModel streamingModel =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .formatter(new OpenAIChatFormatter())
                        .httpTransport(transport)
                        .build();

        String sseResponse =
                "data:"
                    + " {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"!\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";

        mockServer.enqueue(
                new MockResponse()
                        .setBody(sseResponse)
                        .setHeader("Content-Type", "text/event-stream"));

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Say hello").build()))
                                .build());

        StepVerifier.create(streamingModel.stream(messages, null, null))
                .assertNext(
                        response -> {
                            assertNotNull(response);
                            // First chunk might be role assignment
                        })
                .assertNext(
                        response -> {
                            assertNotNull(response);
                            assertNotNull(response.getContent());
                        })
                .thenCancel()
                .verify();
    }

    @Test
    @DisplayName("Should apply generation options")
    void testApplyOptions() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Response"
                        },
                        "finish_reason": "stop"
                    }]
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        GenerateOptions options =
                GenerateOptions.builder()
                        .temperature(0.7)
                        .maxTokens(1000)
                        .parallelToolCalls(true)
                        .build();

        StepVerifier.create(model.stream(messages, null, options))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();

        // Verify request contains options
        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        String body = request.getBody().readUtf8();
        assertTrue(body.contains("\"temperature\":0.7"));
        assertTrue(body.contains("\"max_tokens\":1000"));
        assertTrue(body.contains("\"parallel_tool_calls\":true"));
    }

    @Test
    @DisplayName("Model-level strict JSON schema default respects request-scoped strict")
    void testStrictJsonSchemaDefault() throws Exception {
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        ResponseFormat unsetStrict = responseFormat(null);
        GenerateOptions options = GenerateOptions.builder().responseFormat(unsetStrict).build();

        enqueueCompletionResponse();
        StepVerifier.create(model.stream(messages, null, options))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();
        JsonNode defaultStrict = responseFormatStrict(mockServer.takeRequest());
        assertTrue(defaultStrict.isMissingNode(), "Default model should omit strict");

        OpenAIChatModel strictModel = modelWithStrictJsonSchema(true);
        enqueueCompletionResponse();
        StepVerifier.create(strictModel.stream(messages, null, options))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();
        JsonNode modelDefaultStrict = responseFormatStrict(mockServer.takeRequest());
        assertTrue(modelDefaultStrict.isBoolean());
        assertTrue(modelDefaultStrict.asBoolean());

        GenerateOptions requestOverride =
                GenerateOptions.builder().responseFormat(responseFormat(false)).build();
        enqueueCompletionResponse();
        StepVerifier.create(strictModel.stream(messages, null, requestOverride))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();
        JsonNode overriddenStrict = responseFormatStrict(mockServer.takeRequest());
        assertTrue(overriddenStrict.isBoolean());
        assertFalse(overriddenStrict.asBoolean());
    }

    private static ResponseFormat responseFormat(Boolean strict) {
        return ResponseFormat.jsonSchema(
                JsonSchema.builder()
                        .name("test_response")
                        .schema(Map.of("type", "object", "properties", Map.of()))
                        .strict(strict)
                        .build());
    }

    private OpenAIChatModel modelWithStrictJsonSchema(Boolean strictJsonSchema) {
        return OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                .formatter(new OpenAIChatFormatter())
                .httpTransport(transport)
                .strictJsonSchema(strictJsonSchema)
                .build();
    }

    @Test
    void toolSubsetUsesEffectiveOptionsAndRejectsUnknownNamesBeforeSending() throws Exception {
        var tools =
                List.of(
                        ToolSchema.builder().name("a").description("first").build(),
                        ToolSchema.builder().name("b").description("second").build());
        var messages = List.of(Msg.builder().role(MsgRole.USER).textContent("Hello").build());
        var received = new AtomicReference<List<String>>();
        var formatter =
                new OpenAIChatFormatter() {
                    @Override
                    public void applyTools(OpenAIRequest request, List<ToolSchema> schemas) {
                        received.set(schemas.stream().map(ToolSchema::getName).toList());
                        super.applyTools(request, schemas);
                    }
                };
        var configured =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .formatter(formatter)
                        .generateOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Auto(List.of("b")))
                                        .build())
                        .build();
        for (String name : List.of("b", "a")) {
            enqueueCompletionResponse();
            GenerateOptions options =
                    name.equals("b")
                            ? null
                            : GenerateOptions.builder()
                                    .toolChoice(new ToolChoice.Auto(List.of(name)))
                                    .build();
            StepVerifier.create(configured.stream(messages, tools, options))
                    .expectNextCount(1)
                    .verifyComplete();
            assertEquals(List.of(name), received.getAndSet(null));
            JsonNode body =
                    JsonUtils.getJsonCodec()
                            .fromJson(
                                    mockServer.takeRequest().getBody().readUtf8(), JsonNode.class);
            assertEquals(1, body.path("tools").size());
            assertEquals(name, body.at("/tools/0/function/name").asText());
            assertEquals("auto", body.path("tool_choice").asText());
        }

        // Per-call unrestricted ToolChoice replaces default allowedTools.
        enqueueCompletionResponse();
        StepVerifier.create(
                        configured.stream(
                                messages,
                                tools,
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Auto())
                                        .build()))
                .expectNextCount(1)
                .verifyComplete();
        assertEquals(List.of("a", "b"), received.getAndSet(null));
        mockServer.takeRequest();

        var invalidSubset =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Required(List.of("missing")))
                        .build();
        StepVerifier.create(Flux.defer(() -> configured.stream(messages, tools, invalidSubset)))
                .expectError(IllegalArgumentException.class)
                .verify();

        var invalidSpecific =
                GenerateOptions.builder().toolChoice(new ToolChoice.Specific("missing")).build();
        StepVerifier.create(Flux.defer(() -> configured.stream(messages, tools, invalidSpecific)))
                .expectError(IllegalArgumentException.class)
                .verify();

        assertEquals(3, mockServer.getRequestCount());
    }

    @Test
    void rejectsDefaultBodyOverridesBeforeSendingRestrictedCalls() {
        var tools = List.of(ToolSchema.builder().name("a").description("first").build());
        var messages = List.of(Msg.builder().role(MsgRole.USER).textContent("Hello").build());
        var options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Auto(List.of("a"))).build();
        for (String key : List.of("tools", "tool_choice")) {
            var defaults =
                    GenerateOptions.builder()
                            .additionalBodyParam(
                                    key,
                                    key.equals("tools")
                                            ? List.of(
                                                    Map.of(
                                                            "type",
                                                            "function",
                                                            "function",
                                                            Map.of("name", "b")))
                                            : "none")
                            .build();
            var configured =
                    OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(
                                    false)
                            .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                            .generateOptions(defaults)
                            .build();
            StepVerifier.create(Flux.defer(() -> configured.stream(messages, tools, options)))
                    .expectErrorMatches(
                            error ->
                                    error instanceof IllegalArgumentException
                                            && error.getMessage().contains(key))
                    .verify(Duration.ofSeconds(5));
        }
        assertEquals(0, mockServer.getRequestCount());
    }

    private void enqueueCompletionResponse() {
        mockServer.enqueue(
                new MockResponse()
                        .setBody(
                                """
                                {
                                    "id": "chatcmpl-123",
                                    "object": "chat.completion",
                                    "created": 1677652280,
                                    "model": "gpt-4",
                                    "choices": [{
                                        "index": 0,
                                        "message": {
                                            "role": "assistant",
                                            "content": "Response"
                                        },
                                        "finish_reason": "stop"
                                    }]
                                }
                                """)
                        .setHeader("Content-Type", "application/json"));
    }

    private static JsonNode responseFormatStrict(RecordedRequest request) throws Exception {
        assertNotNull(request);
        JsonNode body =
                JsonUtils.getJsonCodec().fromJson(request.getBody().readUtf8(), JsonNode.class);
        return body.path("response_format").path("json_schema").path("strict");
    }

    @Test
    @DisplayName("Should return model name")
    void testGetModelName() {
        assertEquals("gpt-4", model.getModelName());
    }

    @Test
    @DisplayName("Should build model with custom endpoint path")
    void testBuildModelWithEndpointPath() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Response"
                        },
                        "finish_reason": "stop"
                    }]
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        // Build model with custom endpoint path
        OpenAIChatModel customPathModel =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .endpointPath("/v4/chat/completions")
                        .formatter(new OpenAIChatFormatter())
                        .httpTransport(transport)
                        .build();

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        StepVerifier.create(customPathModel.stream(messages, null, null))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();

        // Verify request uses custom endpoint path
        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertTrue(
                request.getPath().contains("/v4/chat/completions"),
                "Path should contain custom endpoint path: " + request.getPath());
    }

    @Test
    @DisplayName("Should apply cache_control to request when cacheControl option is enabled")
    void testCacheControlApplied() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Response"
                        },
                        "finish_reason": "stop"
                    }]
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("You are helpful.")
                                                        .build()))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        GenerateOptions options = GenerateOptions.builder().cacheControl(true).build();

        StepVerifier.create(model.stream(messages, null, options))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();

        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        String body = request.getBody().readUtf8();
        assertTrue(
                body.contains("\"cache_control\""),
                "Request body should contain cache_control: " + body);
        assertTrue(
                body.contains("\"ephemeral\""),
                "Request body should contain ephemeral cache type: " + body);
    }

    @Test
    @DisplayName("Should NOT apply cache_control when cacheControl option is not enabled")
    void testCacheControlNotAppliedWhenDisabled() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Response"
                        },
                        "finish_reason": "stop"
                    }]
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("You are helpful.")
                                                        .build()))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        StepVerifier.create(model.stream(messages, null, null))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();

        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        String body = request.getBody().readUtf8();
        assertFalse(
                body.contains("\"cache_control\""),
                "Request body should NOT contain cache_control when disabled: " + body);
    }

    @Test
    @DisplayName("Should build model with default endpoint path when not specified")
    void testBuildModelWithDefaultEndpointPath() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Response"
                        },
                        "finish_reason": "stop"
                    }]
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        // Build model without endpoint path - should use default
        OpenAIChatModel defaultPathModel =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .formatter(new OpenAIChatFormatter())
                        .httpTransport(transport)
                        .build();

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        StepVerifier.create(defaultPathModel.stream(messages, null, null))
                .assertNext(response -> assertNotNull(response))
                .verifyComplete();

        // Verify request uses default endpoint path
        RecordedRequest request = mockServer.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertTrue(
                request.getPath().endsWith("/chat/completions")
                        || request.getPath().contains("/v1/chat/completions"),
                "Path should contain default endpoint path: " + request.getPath());
    }

    // ==========================================================================
    // Proxy configuration tests
    // ==========================================================================

    @Test
    @DisplayName("Should create model with proxy() only")
    void testProxyOnly() {
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
        assertEquals("gpt-4", model.getModelName());
    }

    @Test
    @DisplayName("Should create model with httpTransport() only (no proxy)")
    void testHttpTransportOnly() {
        HttpTransport transport = HttpTransportFactory.getDefault();

        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .httpTransport(transport)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName(
            "Should use factory default transport when neither proxy() nor httpTransport() is set")
    void testDefaultTransportWhenNoneSet() {
        // Neither proxy() nor httpTransport() → should use HttpTransportFactory.getDefault()
        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should prefer httpTransport() over proxy() with warning")
    void testHttpTransportTakesPrecedenceOverProxy() {
        HttpTransport transport = HttpTransportFactory.getDefault();
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        // Both set - httpTransport should take precedence
        // This should log a warning but still build successfully
        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .httpTransport(transport)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should create proxy-only transport without httpTransport()")
    void testProxyCreatesDefaultTransport() {
        ProxyConfig proxy = ProxyConfig.socks5("socks.example.com", 1080);

        // Only proxy(), no httpTransport() → should use default OkHttpTransport with proxy
        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
        // Model should be created with a default transport that has the proxy configured
    }

    @Test
    @DisplayName("Should build proxy with custom HttpTransport containing proxy")
    void testProxyInHttpTransportConfig() {
        // Advanced: proxy configured within the transport itself
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);
        HttpTransport transport =
                OkHttpTransport.builder()
                        .config(
                                HttpTransportConfig.builder()
                                        .proxy(proxy)
                                        .connectTimeout(Duration.ofSeconds(60))
                                        .build())
                        .build();

        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-api-key").modelName("gpt-4").stream(false)
                        .httpTransport(transport)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should enable parallel tool calls when set parallel_tool_calls to true")
    void testEnableParallelToolCalls() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": []
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        ToolSchema tool1 =
                ToolSchema.builder()
                        .name("get_weather")
                        .description("Get weather information")
                        .build();
        ToolSchema tool2 =
                ToolSchema.builder().name("calculate").description("Perform calculations").build();

        model.doStream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.SYSTEM)
                                        .content(
                                                TextBlock.builder()
                                                        .text("You are helpful.")
                                                        .build())
                                        .build(),
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(
                                                TextBlock.builder()
                                                        .text(
                                                                "Get the weather of Shanghai and"
                                                                        + " calculate 1+2+3.")
                                                        .build())
                                        .build()),
                        List.of(tool1, tool2),
                        GenerateOptions.builder().parallelToolCalls(true).build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        String body = recorded.getBody().readUtf8();

        assertTrue(
                body.contains("\"parallel_tool_calls\":true"),
                "Request body should contain parallel_tool_calls with true" + body);

        mockServer.shutdown();
    }

    @Test
    @DisplayName("OpenAIChatModel - Should be NON-BLOCKING in non-streaming mode")
    void testOpenAIChatModelNonBlocking() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-123",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Hello!"
                        },
                        "finish_reason": "stop"
                    }],
                    "usage": {
                        "prompt_tokens": 10,
                        "completion_tokens": 5,
                        "total_tokens": 15
                    }
                }
                """;

        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json")
                        .setBodyDelay(500, TimeUnit.MILLISECONDS));

        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-key").modelName("gpt-4").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .build();

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        CountDownLatch latch = new CountDownLatch(1);
        String currentThreadName = Thread.currentThread().getName();
        AtomicReference<String> streamThreadName = new AtomicReference<>();

        model.stream(messages, null, null)
                .subscribe(
                        response -> {
                            streamThreadName.set(Thread.currentThread().getName());
                            latch.countDown();
                        },
                        error -> latch.countDown());

        latch.await(5, TimeUnit.SECONDS);
        assertNotNull(streamThreadName.get());
        assertNotEquals(
                currentThreadName,
                streamThreadName.get(),
                "OpenAIChatModel should be NON-BLOCKING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName(
            "ReActAgent maxIters summary should succeed when allowedTools is configured on agent or"
                    + " model")
    void testReActAgentMaxItersSummaryWithAllowedTools(boolean modelLevel) throws Exception {
        String toolCallResponse =
                """
                {
                    "id": "chatcmpl-tool-1",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4o",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": null,
                            "tool_calls": [{
                                "id": "call_weather_1",
                                "type": "function",
                                "function": {
                                    "name": "weather",
                                    "arguments": "{}"
                                }
                            }]
                        },
                        "finish_reason": "tool_calls"
                    }],
                    "usage": {
                        "prompt_tokens": 10,
                        "completion_tokens": 5,
                        "total_tokens": 15
                    }
                }
                """;
        String summaryResponse =
                """
                {
                    "id": "chatcmpl-summary-1",
                    "object": "chat.completion",
                    "created": 1677652281,
                    "model": "gpt-4o",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Max-iters summary succeeded"
                        },
                        "finish_reason": "stop"
                    }],
                    "usage": {
                        "prompt_tokens": 20,
                        "completion_tokens": 10,
                        "total_tokens": 30
                    }
                }
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setBody(toolCallResponse)
                        .setHeader("Content-Type", "application/json"));
        mockServer.enqueue(
                new MockResponse()
                        .setBody(summaryResponse)
                        .setHeader("Content-Type", "application/json"));

        ToolChoice allowedChoice = new ToolChoice.Auto(List.of("weather"));
        OpenAIChatModel.Builder modelBuilder =
                OpenAIChatModel.builder().apiKey("test-key").modelName("gpt-4o").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""));
        if (modelLevel) {
            modelBuilder.generateOptions(
                    GenerateOptions.builder().toolChoice(allowedChoice).build());
        }
        OpenAIChatModel model = modelBuilder.build();

        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(simpleTool("weather", "Get weather", "Sunny 22C"));
        toolkit.registerAgentTool(simpleTool("calculator", "Calculate", "42"));

        ReActAgent.Builder agentBuilder =
                ReActAgent.builder()
                        .name("WeatherAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(model)
                        .toolkit(toolkit)
                        .maxIters(1);
        if (!modelLevel) {
            agentBuilder.generateOptions(
                    GenerateOptions.builder().toolChoice(allowedChoice).build());
        }

        try (ReActAgent agent = agentBuilder.build()) {
            Msg result =
                    agent.call(
                                    Msg.builder()
                                            .role(MsgRole.USER)
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("Check weather")
                                                                    .build()))
                                            .build())
                            .block(Duration.ofSeconds(10));

            assertNotNull(result);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals("Max-iters summary succeeded", result.getTextContent());
        }

        RecordedRequest reasoningRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest summaryRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(reasoningRequest);
        assertNotNull(summaryRequest);

        JsonNode reasoningJson =
                JsonUtils.getJsonCodec()
                        .fromJson(reasoningRequest.getBody().readUtf8(), JsonNode.class);
        assertEquals(1, reasoningJson.path("tools").size());
        assertEquals(
                "weather",
                reasoningJson.path("tools").get(0).path("function").path("name").asText());

        JsonNode summaryJson =
                JsonUtils.getJsonCodec()
                        .fromJson(summaryRequest.getBody().readUtf8(), JsonNode.class);
        assertTrue(summaryJson.path("tools").isMissingNode() || summaryJson.path("tools").isNull());
        assertTrue(
                summaryJson.path("tool_choice").isMissingNode()
                        || summaryJson.path("tool_choice").isNull());
    }

    @Test
    @DisplayName("Tool-less auxiliary call should skip model-level allowedTools validation")
    void testToolLessCallSkipsDefaultAllowedToolsValidation() throws Exception {
        String responseJson =
                """
                {
                    "id": "chatcmpl-aux-1",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "gpt-4o",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "Auxiliary response"
                        },
                        "finish_reason": "stop"
                    }],
                    "usage": {
                        "prompt_tokens": 5,
                        "completion_tokens": 3,
                        "total_tokens": 8
                    }
                }
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));
        mockServer.enqueue(
                new MockResponse()
                        .setBody(responseJson)
                        .setHeader("Content-Type", "application/json"));

        OpenAIChatModel model =
                OpenAIChatModel.builder().apiKey("test-key").modelName("gpt-4o").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .generateOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Auto(List.of("weather")))
                                        .build())
                        .build();

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Generate spec").build()))
                                .build());

        // Mirrors tool-less auxiliary callers such as SubagentSpecGenerator / ContextModelCalls.
        assertNotNull(model.stream(messages, null, null).blockLast(Duration.ofSeconds(5)));
        assertNotNull(model.stream(messages, List.of(), null).blockLast(Duration.ofSeconds(5)));

        for (int i = 0; i < 2; i++) {
            RecordedRequest request = mockServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            JsonNode json =
                    JsonUtils.getJsonCodec().fromJson(request.getBody().readUtf8(), JsonNode.class);
            assertTrue(json.path("tools").isMissingNode() || json.path("tools").isNull());
            assertTrue(
                    json.path("tool_choice").isMissingNode() || json.path("tool_choice").isNull());
        }
    }

    @Test
    @DisplayName(
            "GLM model-level Specific with ToolSearchMiddleware preserves downgrade and rejects"
                    + " unknown tools")
    void testGlmModelDefaultSpecificWithToolSearchMiddleware() throws Exception {
        String toolCallResponse =
                """
                {
                    "id": "chatcmpl-glm-1",
                    "object": "chat.completion",
                    "created": 1677652280,
                    "model": "glm-5.2",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": null,
                            "tool_calls": [{
                                "id": "call_weather_glm",
                                "type": "function",
                                "function": {
                                    "name": "weather",
                                    "arguments": "{}"
                                }
                            }]
                        },
                        "finish_reason": "tool_calls"
                    }],
                    "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
                }
                """;
        String finalResponse =
                """
                {
                    "id": "chatcmpl-glm-2",
                    "object": "chat.completion",
                    "created": 1677652281,
                    "model": "glm-5.2",
                    "choices": [{
                        "index": 0,
                        "message": {
                            "role": "assistant",
                            "content": "It is sunny"
                        },
                        "finish_reason": "stop"
                    }],
                    "usage": {"prompt_tokens": 20, "completion_tokens": 6, "total_tokens": 26}
                }
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setBody(toolCallResponse)
                        .setHeader("Content-Type", "application/json"));
        mockServer.enqueue(
                new MockResponse()
                        .setBody(finalResponse)
                        .setHeader("Content-Type", "application/json"));

        AtomicInteger weatherExecutions = new AtomicInteger();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("weather")
                                .description("Get weather")
                                .inputSchema(Map.of("type", "object"))
                                .readOnly(true)) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(PermissionDecision.allow("weather"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        weatherExecutions.incrementAndGet();
                        return Mono.just(ToolResultBlock.text("Sunny 22C"));
                    }
                });
        toolkit.registerAgentTool(simpleTool("other", "Other tool", "unused"));

        OpenAIChatModel glmModel =
                OpenAIChatModel.builder().apiKey("test-key").modelName("glm-5.2").stream(false)
                        .formatter(new GLMFormatter())
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .generateOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("weather"))
                                        .build())
                        .build();

        ToolSearchMiddleware searchMiddleware = new ToolSearchMiddleware(toolkit);

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("GlmSearchAgent")
                        .sysPrompt("You are helpful.")
                        .model(glmModel)
                        .toolkit(toolkit)
                        .middleware(searchMiddleware)
                        .build()) {
            Msg result =
                    agent.call(
                                    Msg.builder()
                                            .role(MsgRole.USER)
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("Check weather")
                                                                    .build()))
                                            .build())
                            .block(Duration.ofSeconds(10));
            assertNotNull(result);
            assertEquals("It is sunny", result.getTextContent());
        }
        assertEquals(1, weatherExecutions.get());

        RecordedRequest firstRequest = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(firstRequest);
        JsonNode firstJson =
                JsonUtils.getJsonCodec()
                        .fromJson(firstRequest.getBody().readUtf8(), JsonNode.class);
        assertEquals("auto", firstJson.path("tool_choice").asText());
        List<String> firstToolNames = new ArrayList<>();
        firstJson
                .path("tools")
                .forEach(node -> firstToolNames.add(node.path("function").path("name").asText()));
        assertTrue(firstToolNames.contains("weather"));
        assertFalse(firstToolNames.contains("other"));

        // Truly unknown model-level Specific target is still rejected before sending HTTP request.
        int requestsBefore = mockServer.getRequestCount();
        OpenAIChatModel unknownGlmModel =
                OpenAIChatModel.builder().apiKey("test-key").modelName("glm-5.2").stream(false)
                        .formatter(new GLMFormatter())
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .generateOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("nonexistent"))
                                        .build())
                        .build();
        try (ReActAgent unknownAgent =
                ReActAgent.builder()
                        .name("UnknownGlmAgent")
                        .sysPrompt("You are helpful.")
                        .model(unknownGlmModel)
                        .toolkit(toolkit)
                        .middleware(searchMiddleware)
                        .build()) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            unknownAgent
                                    .call(
                                            Msg.builder()
                                                    .role(MsgRole.USER)
                                                    .content(
                                                            List.of(
                                                                    TextBlock.builder()
                                                                            .text("Check")
                                                                            .build()))
                                                    .build())
                                    .block(Duration.ofSeconds(10)));
        }
        assertEquals(requestsBefore, mockServer.getRequestCount());
    }

    private static ToolBase simpleTool(String name, String description, String output) {
        return new ToolBase(
                ToolBase.builder()
                        .name(name)
                        .description(description)
                        .inputSchema(Map.of("type", "object"))
                        .readOnly(true)) {
            @Override
            public Mono<PermissionDecision> checkPermissions(
                    Map<String, Object> input, PermissionContextState context) {
                return Mono.just(PermissionDecision.allow(name));
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.just(ToolResultBlock.text(output));
            }
        };
    }
}
