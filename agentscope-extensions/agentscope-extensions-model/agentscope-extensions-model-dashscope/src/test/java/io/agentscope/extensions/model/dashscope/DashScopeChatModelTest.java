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
package io.agentscope.extensions.model.dashscope;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.test.ModelTestUtils;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.dto.DashScopeParameters;
import io.agentscope.extensions.model.dashscope.dto.DashScopeRequest;
import io.agentscope.extensions.model.dashscope.dto.DashScopeSearchOptions;
import io.agentscope.extensions.model.dashscope.dto.DashScopeSkill;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeMultiAgentFormatter;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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
 * Unit tests for DashScopeChatModel.
 *
 * <p>These tests verify the DashScopeChatModel behavior including basic chat, streaming,
 * tool calls, error handling, and retry mechanisms.
 *
 * <p>Tests use mock API responses to avoid actual network calls.
 *
 * <p>Tagged as "unit" - fast running tests without external dependencies.
 */
@Tag("unit")
@DisplayName("DashScopeChatModel Unit Tests")
class DashScopeChatModelTest {

    private DashScopeChatModel model;
    private String mockApiKey;
    private MockWebServer mockServer;

    @BeforeEach
    void setUp() throws IOException {
        mockApiKey = ModelTestUtils.createMockApiKey();

        mockServer = new MockWebServer();
        mockServer.start();
        String baseUrl = mockServer.url("/").toString().replaceAll("/$", "");

        // Create model with builder
        model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .baseUrl(baseUrl)
                        .modelName("qwen-plus")
                        .stream(false)
                        .build();
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
    }

    @Test
    @DisplayName("Should create model with valid configuration")
    void testBasicModelCreation() {
        assertNotNull(model, "Model should be created");
        assertTrue(model.supportsToolChoiceSpecific());

        // Test builder pattern
        DashScopeChatModel customModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-turbo").stream(true)
                        .enableThinking(true)
                        .build();

        assertNotNull(customModel, "Custom model should be created");
    }

    // ========== Streaming Configuration Tests ==========

    @Test
    @DisplayName("Should create streaming model")
    void testStreamingModelCreation() {
        DashScopeChatModel streamingModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .build();

        assertNotNull(streamingModel, "Streaming model should be created");
    }

    @Test
    @DisplayName("Should create non-streaming model")
    void testNonStreamingModelCreation() {
        DashScopeChatModel nonStreamingModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .build();

        assertNotNull(nonStreamingModel, "Non-streaming model should be created");
    }

    @Test
    @DisplayName("Explicit stream=false is honored when thinking mode is enabled")
    void testExplicitNonStreamingHonoredWithThinking() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"request_id\":\"test\",\"output\":{\"choices\":[]}}")
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .enableThinking(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        String body = mockServer.takeRequest().getBody().readUtf8();
        assertTrue(
                body.contains("\"incremental_output\":false"),
                "An explicit stream=false must not be rewritten: " + body);

        mockServer.shutdown();
    }

    @Test
    @DisplayName(
            "Should filter allowedTools on DashScope single-agent and multi-agent wire requests and"
                    + " reject unknown names before HTTP send")
    void testAllowedToolsFilteringForChatAndMultiAgentFormatters() throws Exception {
        String baseUrl = mockServer.url("/").toString().replaceAll("/$", "");
        List<ToolSchema> tools =
                List.of(
                        ToolSchema.builder().name("weather").description("Weather").build(),
                        ToolSchema.builder().name("search").description("Search").build());

        // Single-agent formatter with default subset, per-call override, and unknown rejection.
        DashScopeChatModel singleAgent =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .baseUrl(baseUrl)
                        .modelName("qwen-plus")
                        .stream(false)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Auto(List.of("search")))
                                        .build())
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"request_id\":\"req-1\",\"output\":{\"choices\":[]}}")
                        .setHeader("Content-Type", "application/json"));
        singleAgent.stream(testMessages(), tools, null).blockLast();
        JsonNode defaultBody =
                JsonUtils.getJsonCodec()
                        .fromJson(mockServer.takeRequest().getBody().readUtf8(), JsonNode.class);
        assertEquals(1, defaultBody.at("/parameters/tools").size());
        assertEquals("search", defaultBody.at("/parameters/tools/0/function/name").asText());

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"request_id\":\"req-2\",\"output\":{\"choices\":[]}}")
                        .setHeader("Content-Type", "application/json"));
        singleAgent.stream(
                        testMessages(),
                        tools,
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Auto(List.of("weather")))
                                .build())
                .blockLast();
        JsonNode overrideBody =
                JsonUtils.getJsonCodec()
                        .fromJson(mockServer.takeRequest().getBody().readUtf8(), JsonNode.class);
        assertEquals(1, overrideBody.at("/parameters/tools").size());
        assertEquals("weather", overrideBody.at("/parameters/tools/0/function/name").asText());

        StepVerifier.create(
                        Flux.defer(
                                () ->
                                        singleAgent.stream(
                                                testMessages(),
                                                tools,
                                                GenerateOptions.builder()
                                                        .toolChoice(
                                                                new ToolChoice.Auto(
                                                                        List.of("missing")))
                                                        .build())))
                .expectError(IllegalArgumentException.class)
                .verify();
        assertEquals(2, mockServer.getRequestCount());

        // Multi-agent formatter branch in DashScopeChatModel.streamWithHttpClient.
        DashScopeChatModel multiAgent =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .baseUrl(baseUrl)
                        .modelName("qwen-plus")
                        .stream(false)
                        .formatter(new DashScopeMultiAgentFormatter())
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"request_id\":\"req-3\",\"output\":{\"choices\":[]}}")
                        .setHeader("Content-Type", "application/json"));
        multiAgent.stream(
                        testMessages(),
                        tools,
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Auto(List.of("search")))
                                .build())
                .blockLast();
        JsonNode multiAgentBody =
                JsonUtils.getJsonCodec()
                        .fromJson(mockServer.takeRequest().getBody().readUtf8(), JsonNode.class);
        assertEquals(1, multiAgentBody.at("/parameters/tools").size());
        assertEquals("search", multiAgentBody.at("/parameters/tools/0/function/name").asText());
    }

    @Test
    @DisplayName("Streaming defaults to true when not set explicitly")
    void testStreamingDefaultsTrueWhenUnset() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        String body = mockServer.takeRequest().getBody().readUtf8();
        assertTrue(
                body.contains("\"incremental_output\":true"),
                "Streaming should default to true when unset: " + body);

        mockServer.shutdown();
    }

    @Test
    @DisplayName("A skill on a non-streaming model fails fast with an actionable message")
    void testSkillWithNonStreamingModelIsRejected() {
        DashScopeChatModel nonStreamingModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-doc-turbo").stream(
                                false)
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam(
                                "skill",
                                List.of(
                                        io.agentscope.extensions.model.dashscope.dto.DashScopeSkill
                                                .pptTemplate("news_01")))
                        .build();

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                nonStreamingModel
                                        .doStream(testMessages(), List.of(), options)
                                        .blockLast());
        assertTrue(ex.getMessage().contains("stream mode"), ex.getMessage());
    }

    @Test
    @DisplayName("A per-call skill is merged into the request parameters")
    void testSkillFlowsIntoRequestParameters() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-doc-turbo")
                        .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam(
                                "skill",
                                List.of(
                                        io.agentscope.extensions.model.dashscope.dto.DashScopeSkill
                                                .pptTemplate("news_01")))
                        .build();

        chatModel.doStream(testMessages(), List.of(), options).blockLast();

        String body = server.takeRequest().getBody().readUtf8();
        assertTrue(body.contains("\"skill\""), body);
        assertTrue(body.contains("\"type\":\"ppt\""), body);
        assertTrue(body.contains("\"template_id\":\"news_01\""), body);
        // The skill lands inside `parameters`, next to incremental_output, not at the body root.
        com.fasterxml.jackson.databind.JsonNode root =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        assertTrue(root.path("parameters").has("skill"), body);
        assertTrue(
                root.path("skill").isMissingNode(), "skill must not sit at the body root: " + body);

        server.shutdown();
    }

    private List<Msg> messagesWithThinkingHistory() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("Why?").build())
                        .build(),
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("Because 6*7.").build(),
                                        TextBlock.builder().text("42.").build()))
                        .build(),
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("And 7*8?").build())
                        .build());
    }

    private DashScopeChatModel preserveThinkingModel(
            MockWebServer server, Boolean preserveThinking) {
        return DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen-plus")
                .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(preserveThinking)
                .build();
    }

    private com.fasterxml.jackson.databind.JsonNode captureRequestBody(MockWebServer server)
            throws Exception {
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded, "expected a request within 5s");
        String body = recorded.getBody().readUtf8();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
    }

    @Test
    @DisplayName("preserveThinking(true) replays reasoning_content and sets preserve_thinking")
    void testPreserveThinkingReplaysReasoningContent() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        preserveThinkingModel(server, true)
                .doStream(
                        messagesWithThinkingHistory(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode root = captureRequestBody(server);
        assertTrue(root.path("parameters").path("preserve_thinking").asBoolean(), root.toString());
        com.fasterxml.jackson.databind.JsonNode assistant =
                root.path("input").path("messages").get(1);
        assertEquals("assistant", assistant.path("role").asText());
        assertEquals("Because 6*7.", assistant.path("reasoning_content").asText());
        assertEquals("42.", assistant.path("content").asText());

        server.shutdown();
    }

    @Test
    @DisplayName("Default model sends neither preserve_thinking nor reasoning_content")
    void testPreserveThinkingDisabledByDefault() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        preserveThinkingModel(server, null)
                .doStream(
                        messagesWithThinkingHistory(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode root = captureRequestBody(server);
        assertFalse(root.path("parameters").has("preserve_thinking"), root.toString());
        assertFalse(
                root.path("input").path("messages").get(1).has("reasoning_content"),
                root.toString());

        server.shutdown();
    }

    @Test
    @DisplayName("preserveThinking(false) sends preserve_thinking=false without replay")
    void testPreserveThinkingFalseSendsParameterOnly() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        preserveThinkingModel(server, false)
                .doStream(
                        messagesWithThinkingHistory(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode root = captureRequestBody(server);
        assertTrue(root.path("parameters").has("preserve_thinking"), root.toString());
        assertFalse(root.path("parameters").path("preserve_thinking").asBoolean(), root.toString());
        assertFalse(
                root.path("input").path("messages").get(1).has("reasoning_content"),
                root.toString());

        server.shutdown();
    }

    @Test
    @DisplayName("preserveThinking(true) with an explicit default formatter sends parameter only")
    void testPreserveThinkingWithExplicitFormatterDoesNotReplay() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen-plus")
                .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(new DashScopeChatFormatter())
                .build()
                .doStream(
                        messagesWithThinkingHistory(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode root = captureRequestBody(server);
        assertTrue(root.path("parameters").path("preserve_thinking").asBoolean(), root.toString());
        assertFalse(
                root.path("input").path("messages").get(1).has("reasoning_content"),
                root.toString());

        server.shutdown();
    }

    @Test
    @DisplayName("A replay-enabled formatter without the builder flag replays without parameter")
    void testFormatterReplayWithoutBuilderFlagSendsNoParameter() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen-plus")
                .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .formatter(new DashScopeChatFormatter(true))
                .build()
                .doStream(
                        messagesWithThinkingHistory(), List.of(), GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode root = captureRequestBody(server);
        assertFalse(root.path("parameters").has("preserve_thinking"), root.toString());
        assertEquals(
                "Because 6*7.",
                root.path("input").path("messages").get(1).path("reasoning_content").asText());

        server.shutdown();
    }

    @Test
    @DisplayName("Skill output chunks are annotated with the skill metadata key")
    void testSkillOutputAnnotatedInResponseMetadata() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                "data:"
                                    + " {\"request_id\":\"t\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"outline\"}}]}}\n\n"
                                    + "data:"
                                    + " {\"request_id\":\"t\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"https://example.com/out.pptx\"},\"finish_reason\":\"stop\"}]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-doc-turbo")
                        .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam(
                                "skill",
                                List.of(
                                        io.agentscope.extensions.model.dashscope.dto.DashScopeSkill
                                                .pptTemplate("news_01")))
                        .build();

        List<ChatResponse> responses =
                chatModel.doStream(testMessages(), List.of(), options).collectList().block();

        assertNotNull(responses);
        assertEquals(2, responses.size());
        // The reasoning chunk carries no text content and stays unannotated.
        assertTrue(
                responses.get(0).getMetadata() == null
                        || !responses
                                .get(0)
                                .getMetadata()
                                .containsKey(DashScopeSkill.RESPONSE_METADATA_KEY));
        // The content chunk carries the PPT download URL and is annotated.
        assertEquals(
                DashScopeSkill.TYPE_PPT,
                responses.get(1).getMetadata().get(DashScopeSkill.RESPONSE_METADATA_KEY));

        server.shutdown();
    }

    @Test
    @DisplayName("Responses without a skill stay unannotated")
    void testResponsesWithoutSkillAreNotAnnotated() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                "data:"
                                    + " {\"request_id\":\"t\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"https://example.com/out.pptx\"},\"finish_reason\":\"stop\"}]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-doc-turbo")
                        .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        List<ChatResponse> responses =
                chatModel
                        .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                        .collectList()
                        .block();

        assertNotNull(responses);
        assertEquals(1, responses.size());
        assertTrue(
                responses.get(0).getMetadata() == null
                        || !responses
                                .get(0)
                                .getMetadata()
                                .containsKey(DashScopeSkill.RESPONSE_METADATA_KEY));

        server.shutdown();
    }

    private static List<Msg> testMessages() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("test").build())
                        .build());
    }

    // ========== Thinking Mode Tests ==========

    @Test
    @DisplayName("Should create model with thinking mode enabled")
    void testThinkingModeEnabled() {
        DashScopeChatModel thinkingModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .build();

        assertNotNull(thinkingModel, "Thinking mode model should be created");
    }

    @Test
    @DisplayName("Should create model with thinking mode disabled")
    void testThinkingModeDisabled() {
        DashScopeChatModel noThinkingModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(false)
                        .build();

        assertNotNull(noThinkingModel, "Non-thinking mode model should be created");
    }

    @Test
    @DisplayName("Should create model with thinking mode and budget")
    void testThinkingModeWithBudget() {
        GenerateOptions optionsWithBudget = GenerateOptions.builder().thinkingBudget(500).build();

        DashScopeChatModel thinkingWithBudgetModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .defaultOptions(optionsWithBudget)
                        .build();

        assertNotNull(
                thinkingWithBudgetModel, "Model with thinking mode and budget should be created");
    }

    // ========== EndpointType Builder Tests ==========

    @Test
    @DisplayName("Should create model with explicit EndpointType.MULTIMODAL")
    void testBuilderWithEndpointTypeMultimodal() {
        DashScopeChatModel model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen3.5-plus")
                        .endpointType(EndpointType.MULTIMODAL)
                        .build();

        assertNotNull(model, "Model with MULTIMODAL endpoint type should be created");
    }

    @Test
    @DisplayName("Should create model with explicit EndpointType.TEXT")
    void testBuilderWithEndpointTypeText() {
        DashScopeChatModel model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .endpointType(EndpointType.TEXT)
                        .build();

        assertNotNull(model, "Model with TEXT endpoint type should be created");
    }

    @Test
    @DisplayName("Should create model with EndpointType.AUTO (default behavior)")
    void testBuilderWithEndpointTypeAuto() {
        DashScopeChatModel model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .endpointType(EndpointType.AUTO)
                        .build();

        assertNotNull(model, "Model with AUTO endpoint type should be created");
    }

    @Test
    @DisplayName("Should create model without endpointType (defaults to AUTO)")
    void testBuilderWithoutEndpointType() {
        // This tests backward compatibility - not setting endpointType should still work
        DashScopeChatModel model =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .build();

        assertNotNull(model, "Model without explicit endpointType should be created");
    }

    // ========== Backward Compatible Constructor Tests ==========

    @Test
    @DisplayName("Should create model using overloaded constructor without endpointType")
    void testOverloadedConstructorWithoutEndpointType() {
        // The overloaded constructor without endpointType should delegate to the full constructor
        DashScopeChatModel model =
                new DashScopeChatModel(
                        mockApiKey,
                        "qwen-plus",
                        true,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);

        assertNotNull(model, "Model from overloaded constructor should be created");
        assertEquals("qwen-plus", model.getModelName());
    }

    @Test
    @DisplayName("Should create model using full constructor with explicit endpointType")
    void testFullConstructorWithEndpointType() {
        DashScopeChatModel model =
                new DashScopeChatModel(
                        mockApiKey,
                        "qwen3.5-plus",
                        true,
                        null,
                        null,
                        EndpointType.MULTIMODAL,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);

        assertNotNull(model, "Model from full constructor should be created");
        assertEquals("qwen3.5-plus", model.getModelName());
    }

    // ========== Vision Model Tests ==========

    @Test
    @DisplayName("Should create vision model for qwen-vl-plus")
    void testVisionModelQwenVlPlus() {
        DashScopeChatModel visionModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-vl-plus").build();

        assertNotNull(visionModel, "qwen-vl-plus model should be created");
    }

    @Test
    @DisplayName("Should create vision model for qwen-vl-max")
    void testVisionModelQwenVlMax() {
        DashScopeChatModel visionModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-vl-max").build();

        assertNotNull(visionModel, "qwen-vl-max model should be created");
    }

    @Test
    @DisplayName("Should create vision model for qvq-72b")
    void testVisionModelQvq72b() {
        DashScopeChatModel visionModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qvq-72b").build();

        assertNotNull(visionModel, "qvq-72b model should be created");
    }

    @Test
    @DisplayName("Should handle search mode configuration")
    void testSearchModeConfiguration() {
        DashScopeChatModel searchEnabledModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableSearch(true)
                        .build();

        assertNotNull(searchEnabledModel);

        DashScopeChatModel searchDisabledModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableSearch(false)
                        .build();

        assertNotNull(searchDisabledModel);
    }

    @Test
    @DisplayName("Should create vision model for qvq-7b-preview")
    void testVisionModelQvq7bPreview() {
        DashScopeChatModel visionModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qvq-7b-preview").build();

        assertNotNull(visionModel, "qvq-7b-preview model should be created");
    }

    // ========== Text Model Tests ==========

    @Test
    @DisplayName("Should create text model for qwen-plus")
    void testTextModelQwenPlus() {
        DashScopeChatModel textModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").build();

        assertNotNull(textModel, "qwen-plus model should be created");
    }

    @Test
    @DisplayName("Should create text model for qwen-max")
    void testTextModelQwenMax() {
        DashScopeChatModel textModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-max").build();

        assertNotNull(textModel, "qwen-max model should be created");
    }

    @Test
    @DisplayName("Should create text model for qwen-turbo")
    void testTextModelQwenTurbo() {
        DashScopeChatModel textModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-turbo").build();

        assertNotNull(textModel, "qwen-turbo model should be created");
    }

    // ========== Default Options Tests ==========

    @Test
    @DisplayName("Should create with default options")
    void testDefaultOptions() {
        GenerateOptions options =
                GenerateOptions.builder().temperature(0.8).maxTokens(2000).topP(0.9).build();

        DashScopeChatModel modelWithOptions =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .defaultOptions(options)
                        .build();

        assertNotNull(modelWithOptions, "Model with default options should be created");
    }

    @Test
    @DisplayName("Should create with base URL")
    void testCustomBaseUrl() {
        DashScopeChatModel modelWithBaseUrl =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .baseUrl("https://custom.dashscope.com")
                        .build();

        assertNotNull(modelWithBaseUrl);
    }

    @Test
    @DisplayName("Should handle all generation options")
    void testAllGenerateOptions() {
        GenerateOptions fullOptions =
                GenerateOptions.builder()
                        .temperature(0.7)
                        .maxTokens(1500)
                        .topP(0.9)
                        .thinkingBudget(2000)
                        .build();

        DashScopeChatModel modelWithFullOptions =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .defaultOptions(fullOptions)
                        .build();

        assertNotNull(modelWithFullOptions);
    }

    @Test
    @DisplayName("Should handle empty messages list")
    void testEmptyMessagesList() {
        List<Msg> emptyMessages = new ArrayList<>();

        // This should not throw during call preparation
        assertDoesNotThrow(
                () -> {
                    DashScopeChatModel testModel =
                            DashScopeChatModel.builder()
                                    .apiKey(mockApiKey)
                                    .modelName("qwen-plus")
                                    .build();
                    assertNotNull(testModel);
                });
    }

    @Test
    @DisplayName("Should support different formatter types")
    void testDifferentFormatterTypes() {
        // Chat formatter
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .formatter(new DashScopeChatFormatter())
                        .build();
        assertNotNull(chatModel);

        // MultiAgent formatter
        DashScopeChatModel multiAgentModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .formatter(new DashScopeMultiAgentFormatter())
                        .build();
        assertNotNull(multiAgentModel);
    }

    @Test
    @DisplayName("Should build with all builder methods")
    void testCompleteBuilder() {
        GenerateOptions options =
                GenerateOptions.builder()
                        .temperature(0.8)
                        .maxTokens(2000)
                        .topP(0.95)
                        .frequencyPenalty(0.2)
                        .build();

        DashScopeChatModel completeModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .enableThinking(true)
                        .defaultOptions(options)
                        .formatter(new DashScopeChatFormatter())
                        .baseUrl("https://dashscope.aliyuncs.com")
                        .build();

        assertNotNull(completeModel);
        assertNotNull(completeModel.getModelName());
    }

    @Test
    @DisplayName("Should create model with custom base URL")
    void testWithCustomBaseUrl() {
        DashScopeChatModel httpModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .baseUrl("https://custom.dashscope.com")
                        .build();

        assertNotNull(httpModel);
    }

    @Test
    @DisplayName("Should create model for vision models")
    void testForVisionModel() {
        DashScopeChatModel visionModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-vl-max").build();

        assertNotNull(visionModel);
    }

    @Test
    @DisplayName("Should create model for qvq models")
    void testForQvqModel() {
        DashScopeChatModel qvqModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qvq-72b").build();

        assertNotNull(qvqModel);
    }

    @Test
    @DisplayName("Should create model with streaming")
    void testWithStreaming() {
        DashScopeChatModel streamingModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .build();

        assertNotNull(streamingModel);
    }

    @Test
    @DisplayName("Should create model with generation options")
    void testWithGenerateOptions() {
        GenerateOptions options =
                GenerateOptions.builder().temperature(0.7).maxTokens(1000).topP(0.9).build();

        DashScopeChatModel httpModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .defaultOptions(options)
                        .build();

        assertNotNull(httpModel);
    }

    @Test
    @DisplayName("Should create model with thinking mode")
    void testWithThinkingMode() {
        DashScopeChatModel thinkingModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .build();

        assertNotNull(thinkingModel);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Qwen3.8 Flash AUTO routing uses multimodal endpoint and text content parts")
    void testQwen38FlashAutoRoutingAndMessageFormat(boolean streaming) throws Exception {
        String responseJson =
                """
                {"output":{"choices":[{"message":{"role":"assistant","content":[{"text":"Hi"}]},"finish_reason":"stop"}]}}
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(
                                streaming
                                        ? "data: " + responseJson.trim() + "\n\n"
                                        : responseJson));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen3.8-flash")
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .stream(streaming)
                        .build();
        Msg userMsg = Msg.builder().role(MsgRole.USER).textContent("Hello").build();

        StepVerifier.create(chatModel.doStream(List.of(userMsg), List.of(), null))
                .expectNextCount(1)
                .expectComplete()
                .verify(Duration.ofSeconds(10));

        RecordedRequest recorded = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals(DashScopeHttpClient.MULTIMODAL_GENERATION_ENDPOINT, recorded.getPath());
        DashScopeRequest request =
                JsonUtils.getJsonCodec()
                        .fromJson(recorded.getBody().readUtf8(), DashScopeRequest.class);
        assertEquals("qwen3.8-flash", request.getModel());
        assertEquals(
                List.of(Map.of("text", "Hello")),
                request.getInput().getMessages().get(0).getContent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Qwen4 Max AUTO routing uses multimodal endpoint and text content parts")
    void testQwen4MaxAutoRoutingAndMessageFormat(boolean streaming) throws Exception {
        String responseJson =
                """
                {"output":{"choices":[{"message":{"role":"assistant","content":[{"text":"Hi"}]},"finish_reason":"stop"}]}}
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(
                                streaming
                                        ? "data: " + responseJson.trim() + "\n\n"
                                        : responseJson));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .stream(streaming)
                        .build();
        Msg userMsg = Msg.builder().role(MsgRole.USER).textContent("Hello").build();

        StepVerifier.create(chatModel.doStream(List.of(userMsg), List.of(), null))
                .expectNextCount(1)
                .expectComplete()
                .verify(Duration.ofSeconds(10));

        RecordedRequest recorded = mockServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals(DashScopeHttpClient.MULTIMODAL_GENERATION_ENDPOINT, recorded.getPath());
        DashScopeRequest request =
                JsonUtils.getJsonCodec()
                        .fromJson(recorded.getBody().readUtf8(), DashScopeRequest.class);
        assertEquals("qwen4-max", request.getModel());
        assertEquals(
                List.of(Map.of("text", "Hello")),
                request.getInput().getMessages().get(0).getContent());
    }

    @Test
    @DisplayName("DashScope chat model stream with additional headers and params")
    void testDoStreamWithAdditionHeadersAndParams() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .enableThinking(true)
                        .enableSearch(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(TextBlock.builder().text("test").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder()
                                .additionalHeaders(Map.of("custom", "custom-header"))
                                .additionalBodyParams(Map.of("custom", "custom-body"))
                                .additionalQueryParams(Map.of("custom", "custom-query"))
                                .build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        assertEquals("custom-header", recorded.getHeader("custom"));
        assertEquals(
                DashScopeHttpClient.TEXT_GENERATION_ENDPOINT + "?custom=custom-query",
                recorded.getPath());
        assertTrue(recorded.getBody().readUtf8().contains("\"custom\":\"custom-body\""));

        mockServer.shutdown();
    }

    @Test
    @DisplayName("DashScope chat model non-stream with additional headers and params")
    void testDoNonStreamWithAdditionHeadersAndParams() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(true)
                        .stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(TextBlock.builder().text("test").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder()
                                .additionalHeaders(Map.of("custom", "custom-header"))
                                .additionalBodyParams(Map.of("custom", "custom-body"))
                                .additionalQueryParams(Map.of("custom", "custom-query"))
                                .build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        assertEquals("custom-header", recorded.getHeader("custom"));
        assertEquals(
                DashScopeHttpClient.TEXT_GENERATION_ENDPOINT + "?custom=custom-query",
                recorded.getPath());
        assertTrue(recorded.getBody().readUtf8().contains("\"custom\":\"custom-body\""));

        mockServer.shutdown();
    }

    @Test
    @DisplayName("DashScope chat model apply thinking mode")
    void testApplyThinkingMode() {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .enableSearch(false)
                        .build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .parameters(DashScopeParameters.builder().build())
                        .build();

        GenerateOptions options = GenerateOptions.builder().thinkingBudget(100).build();

        assertDoesNotThrow(() -> invokeApplyThinkingMode(chatModel, request, options));

        assertTrue(request.getParameters().getEnableThinking());
        assertFalse(request.getParameters().getEnableSearch());
        assertEquals(100, request.getParameters().getThinkingBudget());
    }

    @Test
    @DisplayName("DashScope chat model should degrade forced tool_choice in thinking mode")
    void testApplyThinkingModeDegradesForcedToolChoice() throws Throwable {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .parameters(
                                DashScopeParameters.builder()
                                        .toolChoice(
                                                Map.of(
                                                        "type",
                                                        "function",
                                                        "function",
                                                        Map.of("name", "generate_response")))
                                        .build())
                        .build();

        GenerateOptions options = GenerateOptions.builder().build();

        assertDoesNotThrow(() -> invokeApplyThinkingMode(chatModel, request, options));
        assertEquals("auto", request.getParameters().getToolChoice());
    }

    @Test
    @DisplayName("DashScope chat model should ignore a null request when degrading")
    void testDegradeForcedToolChoiceWithNullRequest() throws Throwable {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .build();

        assertDoesNotThrow(() -> invokeDegradeForcedToolChoiceForThinkingMode(chatModel, null));
    }

    @Test
    @DisplayName("DashScope chat model should ignore missing parameters when degrading")
    void testDegradeForcedToolChoiceWithNullParameters() throws Throwable {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(true)
                        .build();

        assertDoesNotThrow(
                () ->
                        invokeDegradeForcedToolChoiceForThinkingMode(
                                chatModel, DashScopeRequest.builder().build()));
    }

    @Test
    @DisplayName("DashScope chat model apply thinking mode with null")
    void testApplyThinkingModeWithNull() {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .parameters(DashScopeParameters.builder().build())
                        .build();

        GenerateOptions options = GenerateOptions.builder().build();

        assertDoesNotThrow(() -> invokeApplyThinkingMode(chatModel, request, options));

        assertNull(request.getParameters().getEnableThinking());
        assertNull(request.getParameters().getEnableSearch());
        assertNull(request.getParameters().getThinkingBudget());
    }

    @Test
    @DisplayName(
            "Should throw an IllegalStateException when setting thinkingBudget while thinking mode"
                    + " is disabled")
    void testApplyThinkingModeValidation() {
        DashScopeChatModel chatModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableThinking(false)
                        .enableSearch(false)
                        .build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .parameters(DashScopeParameters.builder().build())
                        .build();

        GenerateOptions options = GenerateOptions.builder().thinkingBudget(100).build();

        assertThrows(
                IllegalStateException.class,
                () -> invokeApplyThinkingMode(chatModel, request, options));
    }

    @Test
    @DisplayName("DashScope chat model non-stream should throw ModelException when occur error")
    void testDoNonStreamErrorHandling() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(400)
                        .setBody(
                                """
                                {
                                    "request_id" : "cd6fa13d-0f95-47e5-aba1-d676b87b7526",
                                    "code" : "InvalidParameter",
                                    "message" : "This model does not support enable_search."
                                  }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-vl-plus").stream(
                                false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        Flux<ChatResponse> flux =
                chatModel.doStream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(TextBlock.builder().text("test").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().build());

        StepVerifier.create(flux).expectError(ModelException.class).verify();

        RecordedRequest recorded = mockServer.takeRequest();
        assertNotNull(recorded);

        mockServer.shutdown();
    }

    // ========== Encryption Configuration Tests ==========

    @Test
    @DisplayName("Should create model with encryption enabled")
    void testModelWithEncryption() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        try {
            // Mock public key API response
            String publicKeyResponse =
                    """
                    {
                      "request_id": "test-request-id",
                      "data": {
                        "public_key": "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAnojrB579xgPQN5f46SvoRAiQBPWBaPzWh7hp51fWI+OsQk7KqH0qMcw8i0eK5rfOvJIPujOQgnes1ph9/gKAst9NzXVIl9JJYUSPtzTvOabhp4yvS3KBf9g3xHYVjYgW33SOY74Ue/tgbCXn717rV6gXb4sVvq9XK/1BrDcGbEOQEZEgBTFkm/g3lpWLQtACwwqHffoA9eQtkkz15ZFKosAgbR8LedfIvxAl2zk15REzxXiRcFgc9/tLF0U1t2Sxt9FkQefxYwn6EZawTsRJvf4kqF3MaPdTcDbOp0iSNvCl2qzPSf/F+Oll2CUM1tFAEu81oa4l0WaDR3UtvqOtyQIDAQAB",
                        "public_key_id": "1"
                      }
                    }
                    """;

            mockServer.enqueue(
                    new MockResponse()
                            .setResponseCode(200)
                            .setBody(publicKeyResponse)
                            .setHeader("Content-Type", "application/json"));

            String baseUrl = mockServer.url("/").toString().replaceAll("/$", "");

            DashScopeChatModel encryptedModel =
                    DashScopeChatModel.builder()
                            .apiKey(mockApiKey)
                            .modelName("qwen-max")
                            .enableEncrypt(true)
                            .baseUrl(baseUrl)
                            .httpTransport(OkHttpTransport.builder().build())
                            .build();

            assertNotNull(encryptedModel, "Encrypted model should be created");

            // Verify that the public key API was called
            RecordedRequest recorded = mockServer.takeRequest();
            assertEquals(DashScopeHttpClient.PUBLIC_KEYS_ENDPOINT, recorded.getPath());
            assertEquals("Bearer " + mockApiKey, recorded.getHeader("Authorization"));
        } finally {
            mockServer.shutdown();
        }
    }

    @Test
    @DisplayName("Should create model without encryption (default)")
    void testModelWithoutEncryption() {
        DashScopeChatModel normalModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").build();

        assertNotNull(normalModel, "Normal model should be created");
    }

    @Test
    @DisplayName("Should create model with encryption disabled explicitly")
    void testModelWithEncryptionDisabled() {
        DashScopeChatModel model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen-plus")
                        .enableEncrypt(false)
                        .build();

        assertNotNull(model, "Model with encryption disabled should be created");
    }

    @Test
    @DisplayName("Should throw exception when public key fetch fails")
    void testModelWithEncryptionFetchFails() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        try {
            // Mock error response from public key API
            mockServer.enqueue(
                    new MockResponse()
                            .setResponseCode(500)
                            .setBody("Internal Server Error")
                            .setHeader("Content-Type", "text/plain"));

            String baseUrl = mockServer.url("/").toString().replaceAll("/$", "");

            assertThrows(
                    DashScopeHttpClient.DashScopeHttpException.class,
                    () ->
                            DashScopeChatModel.builder()
                                    .apiKey(mockApiKey)
                                    .modelName("qwen-max")
                                    .enableEncrypt(true)
                                    .baseUrl(baseUrl)
                                    .httpTransport(OkHttpTransport.builder().build())
                                    .build());
        } finally {
            mockServer.shutdown();
        }
    }

    @Test
    @DisplayName("Should apply cache_control to request when cacheControl option is enabled")
    void testCacheControlApplied() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(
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
                                        .content(TextBlock.builder().text("Hello").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().cacheControl(true).build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        String body = recorded.getBody().readUtf8();
        assertTrue(
                body.contains("\"cache_control\""),
                "Request body should contain cache_control: " + body);
        assertTrue(
                body.contains("\"ephemeral\""),
                "Request body should contain ephemeral cache type: " + body);

        mockServer.shutdown();
    }

    @Test
    @DisplayName("Should NOT apply cache_control when cacheControl option is not enabled")
    void testCacheControlNotAppliedWhenDisabled() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .build();

        chatModel
                .doStream(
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
                                        .content(TextBlock.builder().text("Hello").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        String body = recorded.getBody().readUtf8();
        assertFalse(
                body.contains("\"cache_control\""),
                "Request body should NOT contain cache_control when disabled: " + body);

        mockServer.shutdown();
    }

    // ==========================================================================
    // Proxy configuration tests
    // ==========================================================================

    @Test
    @DisplayName("Should create DashScope model with proxy() only")
    void testProxyOnly() {
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        DashScopeChatModel model =
                DashScopeChatModel.builder().apiKey("test-api-key").modelName("qwen-plus").stream(
                                false)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
        assertEquals("qwen-plus", model.getModelName());
    }

    @Test
    @DisplayName("Should create DashScope model with httpTransport() only")
    void testHttpTransportOnly() {
        OkHttpTransport transport = OkHttpTransport.builder().build();

        DashScopeChatModel model =
                DashScopeChatModel.builder().apiKey("test-api-key").modelName("qwen-plus").stream(
                                false)
                        .httpTransport(transport)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should prefer DashScope httpTransport() over proxy() with warning")
    void testHttpTransportTakesPrecedenceOverProxy() {
        OkHttpTransport transport = OkHttpTransport.builder().build();
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        // Both set - httpTransport should take precedence
        // This should log a warning but still build successfully
        DashScopeChatModel model =
                DashScopeChatModel.builder().apiKey("test-api-key").modelName("qwen-plus").stream(
                                false)
                        .httpTransport(transport)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should enable web_extractor tool when set search_strategy to agent_max")
    void testEnableWebExtractorTool() throws Exception {
        DashScopeSearchOptions searchOptions =
                DashScopeSearchOptions.builder()
                        .searchStrategy(DashScopeSearchOptions.SearchStrategy.AGENT_MAX)
                        .build();
        DashScopeParameters parameters =
                DashScopeParameters.builder().searchOptions(searchOptions).build();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .enableThinking(true)
                        .enableSearch(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("search_options", searchOptions)
                                        .build())
                        .build();

        chatModel
                .doStream(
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
                                        .content(TextBlock.builder().text("Hello").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        String body = recorded.getBody().readUtf8();

        assertNotNull(searchOptions);
        assertNotNull(parameters);
        assertSame(
                DashScopeSearchOptions.SearchStrategy.AGENT_MAX,
                parameters.getSearchOptions().getSearchStrategy());
        assertTrue(
                body.contains("\"search_options\""),
                "Request body should contain search_options" + body);
        assertTrue(
                body.contains("\"search_strategy\":\"agent_max\""),
                "Request body should contain search_strategy with agent_max" + body);
    }

    @Test
    @DisplayName("Should enable code_interpreter tool when set enable_code_interpreter to true")
    void testEnableCodeInterpreterTool() throws Exception {
        DashScopeParameters parameters =
                DashScopeParameters.builder().enableCodeInterpreter(true).build();

        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel chatModel =
                DashScopeChatModel.builder().apiKey(mockApiKey).modelName("qwen-plus").stream(false)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("enable_code_interpreter", true)
                                        .build())
                        .build();

        chatModel
                .doStream(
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
                                        .content(TextBlock.builder().text("Hello").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().build())
                .blockLast();

        RecordedRequest recorded = mockServer.takeRequest();
        String body = recorded.getBody().readUtf8();

        assertNotNull(parameters);
        assertTrue(parameters.getEnableCodeInterpreter());
        assertTrue(
                body.contains("\"enable_code_interpreter\":true"),
                "Request body should contain enable_code_interpreter with true" + body);
        mockServer.shutdown();
    }

    @Test
    @DisplayName("Should enable parallel tool calls when set parallel_tool_calls to true")
    void testEnableParallelToolCalls() throws Exception {
        mockServer.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                """
                                        {
                                            "request_id": "test",
                                            "output": {
                                                "choices": []
                                            }
                                        }
                                """)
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
    }

    static class WeatherAnswer {
        public String city;
    }

    @Test
    @DisplayName(
            "DashScope thinking mode structured-output retry keeps allowedTools and excludes other"
                    + " tools")
    void testStructuredOutputRetryPreservesAllowedToolsInThinkingMode() throws Exception {
        String plainTextResponse =
                """
                {
                    "request_id": "req-so-1",
                    "output": {
                        "choices": [{
                            "finish_reason": "stop",
                            "message": {
                                "role": "assistant",
                                "content": "Sunny in Shanghai"
                            }
                        }]
                    },
                    "usage": {"input_tokens": 10, "output_tokens": 5, "total_tokens": 15}
                }
                """;
        String structuredToolCallResponse =
                """
                {
                    "request_id": "req-so-2",
                    "output": {
                        "choices": [{
                            "finish_reason": "tool_calls",
                            "message": {
                                "role": "assistant",
                                "content": "",
                                "tool_calls": [{
                                    "id": "call_so_1",
                                    "type": "function",
                                    "function": {
                                        "name": "generate_response",
                                        "arguments": "{\\"response\\":{\\"city\\":\\"Shanghai\\"}}"
                                    }
                                }]
                            }
                        }]
                    },
                    "usage": {"input_tokens": 20, "output_tokens": 10, "total_tokens": 30}
                }
                """;
        mockServer.enqueue(
                new MockResponse()
                        .setBody(plainTextResponse)
                        .setHeader("Content-Type", "application/json"));
        mockServer.enqueue(
                new MockResponse()
                        .setBody(structuredToolCallResponse)
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel model =
                DashScopeChatModel.builder().apiKey("test-key").modelName("qwen-plus").stream(false)
                        .enableThinking(true)
                        .baseUrl(mockServer.url("/").toString().replaceAll("/$", ""))
                        .build();

        Toolkit toolkit = new Toolkit();
        for (String name : List.of("weather", "other")) {
            toolkit.registerAgentTool(
                    new ToolBase(
                            ToolBase.builder()
                                    .name(name)
                                    .description(name + " tool")
                                    .inputSchema(Map.of("type", "object"))
                                    .readOnly(true)) {
                        @Override
                        public Mono<PermissionDecision> checkPermissions(
                                Map<String, Object> input, PermissionContextState context) {
                            return Mono.just(PermissionDecision.allow(name));
                        }

                        @Override
                        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                            return Mono.just(ToolResultBlock.text("ok"));
                        }
                    });
        }

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("DashScopeSoAgent")
                        .sysPrompt("You are helpful.")
                        .model(model)
                        .toolkit(toolkit)
                        .generateOptions(
                                GenerateOptions.builder()
                                        .toolChoice(
                                                new ToolChoice.Auto(
                                                        List.of("weather", "generate_response")))
                                        .build())
                        .build()) {
            Msg result =
                    agent.call(
                                    Msg.builder()
                                            .role(MsgRole.USER)
                                            .content(TextBlock.builder().text("Weather?").build())
                                            .build(),
                                    WeatherAnswer.class)
                            .block(Duration.ofSeconds(10));
            assertNotNull(result);
            assertEquals("Shanghai", result.getStructuredData(WeatherAnswer.class).city);
        }

        for (int round = 0; round < 2; round++) {
            RecordedRequest recorded = mockServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(recorded);
            JsonNode json =
                    JsonUtils.getJsonCodec()
                            .fromJson(recorded.getBody().readUtf8(), JsonNode.class);
            JsonNode params = json.path("parameters");
            assertEquals("auto", params.path("tool_choice").asText());
            List<String> toolNames = new ArrayList<>();
            params.path("tools")
                    .forEach(node -> toolNames.add(node.path("function").path("name").asText()));
            assertEquals(List.of("weather", "generate_response"), toolNames);
        }
    }

    /**
     *  Use reflection to invoke applyThinkingMode
     *
     * @param model the dashscope model
     * @param request the dashscope API request DTO
     * @param options the generation options for LLM models
     * @throws Throwable throw the target exception
     */
    private void invokeApplyThinkingMode(
            DashScopeChatModel model, DashScopeRequest request, GenerateOptions options)
            throws Throwable {
        try {
            Method method =
                    DashScopeChatModel.class.getDeclaredMethod(
                            "applyThinkingMode", DashScopeRequest.class, GenerateOptions.class);
            method.setAccessible(true);
            method.invoke(model, request, options);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    /**
     * Use reflection to invoke degradeForcedToolChoiceForThinkingMode.
     *
     * @param model the dashscope model
     * @param request the dashscope API request DTO
     * @throws Throwable throw the target exception
     */
    private void invokeDegradeForcedToolChoiceForThinkingMode(
            DashScopeChatModel model, DashScopeRequest request) throws Throwable {
        try {
            Method method =
                    DashScopeChatModel.class.getDeclaredMethod(
                            "degradeForcedToolChoiceForThinkingMode", DashScopeRequest.class);
            method.setAccessible(true);
            method.invoke(model, request);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }
}
