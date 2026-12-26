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

import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.test.ModelTestUtils;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.dto.DashScopeMessage;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
    @DisplayName(
            "SSE summary deltas, standalone encrypted frames, tool calls, and usage aggregate"
                    + " cleanly")
    void testStreamAggregatesSummarizedThinkingAndLastEncryptedContent() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String sse =
                "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"甲\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"乙\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\"T+/1==\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\"T+/1==\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\""
                    + " T+/2== \"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"答案\"}],\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"city\\\":\"}}]}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-sse\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"tool_calls\":[{\"type\":\"function\",\"function\":{\"arguments\":\"\\\"SF\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]},\"usage\":{\"input_tokens\":12,\"output_tokens\":7,\"output_tokens_details\":{\"reasoning_tokens\":3}}}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(sse)
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel qwen4Model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(false)
                        .build();

        List<ChatResponse> chunks =
                qwen4Model
                        .doStream(
                                testMessages(),
                                List.of(),
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .collectList()
                        .block();
        assertNotNull(chunks);

        ReasoningContext context = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            context.processChunk(chunk);
        }
        Msg aggregated = context.buildFinalMessage();
        assertNotNull(aggregated);
        List<ThinkingBlock> thinkingBlocks = aggregated.getContentBlocks(ThinkingBlock.class);
        assertEquals(1, thinkingBlocks.size());
        assertEquals("甲乙", thinkingBlocks.get(0).getThinking());
        assertEquals(
                " T+/2== ",
                thinkingBlocks
                        .get(0)
                        .getMetadata()
                        .get(DashScopeMessage.ENCRYPTED_CONTENT_METADATA_KEY));
        assertEquals("答案", aggregated.getFirstContentBlock(TextBlock.class).getText());
        List<ToolUseBlock> toolCalls = aggregated.getContentBlocks(ToolUseBlock.class);
        assertEquals(1, toolCalls.size());
        assertEquals("call_1", toolCalls.get(0).getId());
        assertEquals("lookup", toolCalls.get(0).getName());
        assertEquals("{\"city\":\"SF\"}", toolCalls.get(0).getContent());
        assertEquals(12, context.getChatUsage().getInputTokens());
        assertEquals(7, context.getChatUsage().getOutputTokens());
        assertEquals(3, context.getChatUsage().getReasoningTokens());

        server.shutdown();
    }

    @Test
    @DisplayName("SSE encrypted-only frame without summary is received even when replay is off")
    void testStreamReceivesEncryptedOnlyBlockWhenReplayDisabled() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String sse =
                "data:"
                    + " {\"request_id\":\"r-only\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\"T+/only==\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-only\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]},\"usage\":{\"input_tokens\":5,\"output_tokens\":2}}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(sse)
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel qwen4Model =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .build();

        List<ChatResponse> chunks =
                qwen4Model
                        .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                        .collectList()
                        .block();
        assertNotNull(chunks);

        ReasoningContext context = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            context.processChunk(chunk);
        }
        Msg aggregated = context.buildFinalMessage();
        assertNotNull(aggregated);
        List<ThinkingBlock> thinkingBlocks = aggregated.getContentBlocks(ThinkingBlock.class);
        assertEquals(1, thinkingBlocks.size());
        assertEquals("", thinkingBlocks.get(0).getThinking());
        assertEquals(
                "T+/only==",
                thinkingBlocks
                        .get(0)
                        .getMetadata()
                        .get(DashScopeMessage.ENCRYPTED_CONTENT_METADATA_KEY));
        ToolUseBlock toolCall = aggregated.getFirstContentBlock(ToolUseBlock.class);
        assertEquals("call_2", toolCall.getId());
        assertEquals("ping", toolCall.getName());
        assertEquals("{}", toolCall.getContent());
        assertEquals(5, context.getChatUsage().getInputTokens());
        assertEquals(2, context.getChatUsage().getOutputTokens());

        server.shutdown();
    }

    private Msg assistantHistoryWithEncrypted(String summary, String encrypted, String text) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(
                        List.of(
                                ThinkingBlock.builder()
                                        .thinking(summary)
                                        .metadata(
                                                Map.of(
                                                        DashScopeMessage
                                                                .ENCRYPTED_CONTENT_METADATA_KEY,
                                                        encrypted))
                                        .build(),
                                TextBlock.builder().text(text).build()))
                .build();
    }

    private void enqueueEmptySse(MockWebServer server) {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("data: {\"request_id\":\"test\",\"output\":{\"choices\":[]}}\n\n")
                        .setHeader("Content-Type", "text/event-stream"));
    }

    private void assertNoEncryptedContentAnywhere(
            com.fasterxml.jackson.databind.JsonNode root, String... forbiddenMarkers) {
        com.fasterxml.jackson.databind.JsonNode messages = root.path("input").path("messages");
        assertTrue(messages.isArray() && !messages.isEmpty(), root.toString());
        boolean sawAssistant = false;
        for (com.fasterxml.jackson.databind.JsonNode message : messages) {
            if ("assistant".equals(message.path("role").asText())) {
                sawAssistant = true;
            }
            assertFalse(message.has("encrypted_content"), root.toString());
        }
        assertTrue(sawAssistant, "expected at least one assistant message in " + root);
        String serialized = root.toString();
        for (String marker : forbiddenMarkers) {
            assertFalse(serialized.contains(marker), "unexpected ciphertext leak in " + serialized);
        }
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }

    @Test
    @DisplayName("Encrypted content replay stays disabled unless all request-level gates pass")
    void testEncryptedContentReplayGatedByFinalRequestParameters() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");
        List<Msg> history =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("q1").build())
                                .build(),
                        assistantHistoryWithEncrypted("S", "T+/gate==", "A"),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("q2").build())
                                .build());
        GenerateOptions summarized =
                GenerateOptions.builder()
                        .additionalBodyParam("thinking_display", "summarized")
                        .build();
        GenerateOptions summarizedAndOverrideTrue =
                GenerateOptions.builder()
                        .additionalBodyParam("thinking_display", "summarized")
                        .additionalBodyParam("enable_thinking", true)
                        .additionalBodyParam("preserve_thinking", true)
                        .build();

        // 1. Default preserveThinking (null) even with additionalBodyParams trying to enable it
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .build()
                .doStream(history, List.of(), summarizedAndOverrideTrue)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 2. Builder preserveThinking(false) even with additionalBodyParams trying to enable it
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(false)
                .build()
                .doStream(history, List.of(), summarizedAndOverrideTrue)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 3. Explicit default formatter (preserveThinking=false)
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(new DashScopeChatFormatter())
                .build()
                .doStream(history, List.of(), summarizedAndOverrideTrue)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 3b. Disabled formatter subclass delegating to a replay-enabled formatter (P2-1)
        DashScopeChatFormatter disabledDelegatingFormatter =
                new DashScopeChatFormatter() {
                    private final DashScopeChatFormatter delegate =
                            new DashScopeChatFormatter(true);

                    @Override
                    public List<DashScopeMessage> formatMultiModal(
                            List<Msg> messages, GenerateOptions options) {
                        return delegate.formatMultiModal(messages, options);
                    }
                };
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(disabledDelegatingFormatter)
                .build()
                .doStream(history, List.of(), summarized)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 3c. Replay-enabled formatter subclass rewriting request.model to another model (P1-1)
        DashScopeChatFormatter modelRewritingFormatter =
                new DashScopeChatFormatter(true) {
                    @Override
                    public DashScopeRequest buildRequest(
                            String model,
                            List<DashScopeMessage> messages,
                            boolean stream,
                            GenerateOptions options,
                            GenerateOptions defaultOptions,
                            List<ToolSchema> tools,
                            io.agentscope.core.model.ToolChoice toolChoice) {
                        DashScopeRequest req =
                                super.buildRequest(
                                        model,
                                        messages,
                                        stream,
                                        options,
                                        defaultOptions,
                                        tools,
                                        toolChoice);
                        req.setModel("qwen-plus");
                        return req;
                    }
                };
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(modelRewritingFormatter)
                .build()
                .doStream(history, List.of(), summarized)
                .blockLast();
        com.fasterxml.jackson.databind.JsonNode rewrittenReq = captureRequestBody(server);
        assertEquals("qwen-plus", rewrittenReq.path("model").asText(), rewrittenReq.toString());
        assertNoEncryptedContentAnywhere(rewrittenReq, "T+/gate==");

        // 3d. Builder preserveThinking(null/false) paired with explicit
        // DashScopeChatFormatter(true)
        for (Boolean builderFlag : new Boolean[] {null, Boolean.FALSE}) {
            enqueueEmptySse(server);
            DashScopeChatModel.builder()
                    .apiKey(mockApiKey)
                    .modelName("qwen4-max")
                    .baseUrl(baseUrl)
                    .httpTransport(OkHttpTransport.builder().build())
                    .enableThinking(true)
                    .preserveThinking(builderFlag)
                    .formatter(new DashScopeChatFormatter(true))
                    .build()
                    .doStream(history, List.of(), summarizedAndOverrideTrue)
                    .blockLast();
            com.fasterxml.jackson.databind.JsonNode req = captureRequestBody(server);
            assertEquals(
                    "S",
                    req.path("input").path("messages").get(1).path("reasoning_content").asText());
            assertNoEncryptedContentAnywhere(req, "T+/gate==");
        }

        // 4. Builder enableThinking(false) even with additionalBodyParam enable_thinking=true
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(false)
                .preserveThinking(true)
                .build()
                .doStream(history, List.of(), summarizedAndOverrideTrue)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 5. Missing effective enable_thinking
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .preserveThinking(true)
                .build()
                .doStream(history, List.of(), summarized)
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        DashScopeChatModel enabledModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(true)
                        .build();

        // 6. additionalBodyParams overrides enable_thinking=false
        enqueueEmptySse(server);
        enabledModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "summarized")
                                .additionalBodyParam("enable_thinking", false)
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 7. additionalBodyParams overrides preserve_thinking=false
        enqueueEmptySse(server);
        enabledModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "summarized")
                                .additionalBodyParam("preserve_thinking", false)
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 7b. additionalBodyParams overrides enable_thinking/preserve_thinking/thinking_display to
        // null
        for (String overriddenKey :
                List.of("enable_thinking", "preserve_thinking", "thinking_display")) {
            Map<String, Object> overrideParams = new HashMap<>();
            overrideParams.put("thinking_display", "summarized");
            overrideParams.put(overriddenKey, null);
            enqueueEmptySse(server);
            enabledModel
                    .doStream(
                            history,
                            List.of(),
                            GenerateOptions.builder().additionalBodyParams(overrideParams).build())
                    .blockLast();
            assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");
        }

        // 8. Non-boolean enable_thinking / preserve_thinking strings
        enqueueEmptySse(server);
        enabledModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "summarized")
                                .additionalBodyParam("enable_thinking", "true")
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        enqueueEmptySse(server);
        enabledModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "summarized")
                                .additionalBodyParam("preserve_thinking", "true")
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 9. Missing or non-summarized thinking_display
        enqueueEmptySse(server);
        enabledModel.doStream(history, List.of(), GenerateOptions.builder().build()).blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        enqueueEmptySse(server);
        enabledModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "full")
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");

        // 10. Other models including dated snapshot (exact match only, no alias inference)
        for (String otherModel : List.of("qwen-plus", "qwen3.8-max", "qwen4-max-2026-11-01")) {
            enqueueEmptySse(server);
            DashScopeChatModel.builder()
                    .apiKey(mockApiKey)
                    .modelName(otherModel)
                    .baseUrl(baseUrl)
                    .httpTransport(OkHttpTransport.builder().build())
                    .enableThinking(true)
                    .preserveThinking(true)
                    .build()
                    .doStream(history, List.of(), summarized)
                    .blockLast();
            assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/gate==");
        }

        // 11. Multi-agent formatter merges history into a user turn and never replays
        // encrypted_content automatically
        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(new DashScopeMultiAgentFormatter())
                .build()
                .doStream(history, List.of(), summarized)
                .blockLast();
        com.fasterxml.jackson.databind.JsonNode multiAgentReq = captureRequestBody(server);
        com.fasterxml.jackson.databind.JsonNode multiAgentMessages =
                multiAgentReq.path("input").path("messages");
        assertTrue(
                multiAgentMessages.isArray() && !multiAgentMessages.isEmpty(),
                multiAgentReq.toString());
        for (com.fasterxml.jackson.databind.JsonNode message : multiAgentMessages) {
            assertFalse(message.has("encrypted_content"), multiAgentReq.toString());
        }
        assertFalse(multiAgentReq.toString().contains("T+/gate=="), multiAgentReq.toString());

        server.shutdown();
    }

    @Test
    @DisplayName(
            "Final role check strips encrypted_content rewritten to non-assistant while keeping"
                    + " other assistants")
    void testFinalRequestRoleGateClearsRewrittenAssistantEncryptedContent() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");
        List<Msg> history =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("q1").build())
                                .build(),
                        assistantHistoryWithEncrypted("S1", "T+/first==", "A1"),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("q2").build())
                                .build(),
                        assistantHistoryWithEncrypted("S2", "T+/second==", "A2"));

        DashScopeChatFormatter roleRewritingFormatter =
                new DashScopeChatFormatter(true) {
                    @Override
                    public DashScopeRequest buildRequest(
                            String model,
                            List<DashScopeMessage> messages,
                            boolean stream,
                            GenerateOptions options,
                            GenerateOptions defaultOptions,
                            List<ToolSchema> tools,
                            io.agentscope.core.model.ToolChoice toolChoice) {
                        DashScopeRequest req =
                                super.buildRequest(
                                        model,
                                        messages,
                                        stream,
                                        options,
                                        defaultOptions,
                                        tools,
                                        toolChoice);
                        for (DashScopeMessage message : req.getInput().getMessages()) {
                            if ("assistant".equals(message.getRole())) {
                                message.setRole("user");
                                break;
                            }
                        }
                        return req;
                    }
                };

        enqueueEmptySse(server);
        DashScopeChatModel.builder()
                .apiKey(mockApiKey)
                .modelName("qwen4-max")
                .baseUrl(baseUrl)
                .httpTransport(OkHttpTransport.builder().build())
                .enableThinking(true)
                .preserveThinking(true)
                .formatter(roleRewritingFormatter)
                .build()
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking_display", "summarized")
                                .build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode req = captureRequestBody(server);
        com.fasterxml.jackson.databind.JsonNode messages = req.path("input").path("messages");
        assertEquals(4, messages.size(), req.toString());
        assertEquals("user", messages.get(1).path("role").asText());
        assertFalse(messages.get(1).has("encrypted_content"), req.toString());
        assertEquals("assistant", messages.get(3).path("role").asText());
        assertEquals("T+/second==", messages.get(3).path("encrypted_content").asText());
        assertEquals("S2", messages.get(3).path("reasoning_content").asText());
        assertFalse(req.toString().contains("T+/first=="), req.toString());

        server.shutdown();
    }

    @Test
    @DisplayName(
            "Two-turn streaming and non-streaming responses survive JSON round-trip and replay per"
                    + " assistant message without mutating history or defaultOptions")
    void testTwoTurnEncryptedContentRoundTripAndModelReuse() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");

        String turn1Sse =
                "data:"
                    + " {\"request_id\":\"t1\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"S1\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"t1\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\"T+/1==\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"t1\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\"a\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(turn1Sse)
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel streamingModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(true)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .build();

        List<ChatResponse> turn1Chunks =
                streamingModel
                        .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                        .collectList()
                        .block();
        assertNotNull(turn1Chunks);
        captureRequestBody(server);
        ReasoningContext ctx = new ReasoningContext("assistant");
        turn1Chunks.forEach(ctx::processChunk);
        Msg turn1Msg = ctx.buildFinalMessage();
        assertNotNull(turn1Msg);

        // Non-streaming turn matching the design.md payload shape
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(
                                "{\"request_id\":\"t2\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"S\",\"encrypted_content\":\"T+/2==\",\"content\":[{\"text\":\"A\"}]}}]}}")
                        .setHeader("Content-Type", "application/json"));

        DashScopeChatModel nonStreamingModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .stream(false)
                        .enableThinking(true)
                        .preserveThinking(true)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .build();

        ChatResponse turn2Resp =
                nonStreamingModel
                        .doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                        .blockLast();
        assertNotNull(turn2Resp);
        captureRequestBody(server);
        Msg turn2Msg = AssistantMessage.builder().content(turn2Resp.getContent()).build();

        // JSON round-trip both real parsed messages
        var codec = JsonUtils.getJsonCodec();
        Msg turn1Restored = codec.fromJson(codec.toJson(turn1Msg), Msg.class);
        Msg turn2Restored = codec.fromJson(codec.toJson(turn2Msg), Msg.class);

        List<Msg> history =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("u1").build())
                                .build(),
                        turn1Restored,
                        Msg.builder()
                                .role(MsgRole.TOOL)
                                .content(
                                        ToolResultBlock.builder()
                                                .id("call_1")
                                                .name("lookup")
                                                .output(TextBlock.builder().text("result").build())
                                                .build())
                                .build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("u2").build())
                                .build(),
                        turn2Restored,
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("u3").build())
                                .build());

        // Call 1: replay enabled via defaultOptions (summarized)
        enqueueEmptySse(server);
        streamingModel.doStream(history, List.of(), GenerateOptions.builder().build()).blockLast();
        com.fasterxml.jackson.databind.JsonNode req1 = captureRequestBody(server);
        com.fasterxml.jackson.databind.JsonNode enableNode =
                req1.path("parameters").path("enable_thinking");
        com.fasterxml.jackson.databind.JsonNode preserveNode =
                req1.path("parameters").path("preserve_thinking");
        assertTrue(enableNode.isBoolean() && enableNode.booleanValue(), req1.toString());
        assertTrue(preserveNode.isBoolean() && preserveNode.booleanValue(), req1.toString());
        assertEquals(
                "summarized",
                req1.path("parameters").path("thinking_display").asText(),
                req1.toString());
        String req1Json = req1.toString();
        assertEquals(1, countOccurrences(req1Json, "T+/1=="), req1Json);
        assertEquals(1, countOccurrences(req1Json, "T+/2=="), req1Json);

        com.fasterxml.jackson.databind.JsonNode msgs1 = req1.path("input").path("messages");
        assertEquals(6, msgs1.size(), req1.toString());
        assertFalse(msgs1.get(0).has("encrypted_content"), req1.toString());
        assertEquals("assistant", msgs1.get(1).path("role").asText());
        assertEquals("S1", msgs1.get(1).path("reasoning_content").asText());
        assertEquals("T+/1==", msgs1.get(1).path("encrypted_content").asText());
        assertEquals("", msgs1.get(1).path("content").get(0).path("text").asText());
        assertEquals("call_1", msgs1.get(1).path("tool_calls").get(0).path("id").asText());
        assertEquals(
                "{\"q\":\"a\"}",
                msgs1.get(1).path("tool_calls").get(0).path("function").path("arguments").asText());
        assertFalse(msgs1.get(2).has("encrypted_content"), req1.toString());
        assertFalse(msgs1.get(3).has("encrypted_content"), req1.toString());
        assertEquals("assistant", msgs1.get(4).path("role").asText());
        assertEquals("S", msgs1.get(4).path("reasoning_content").asText());
        assertEquals("T+/2==", msgs1.get(4).path("encrypted_content").asText());
        assertEquals("A", msgs1.get(4).path("content").get(0).path("text").asText());
        assertFalse(msgs1.get(5).has("encrypted_content"), req1.toString());

        // Call 2: reuse same model with preserve_thinking overridden to false
        enqueueEmptySse(server);
        streamingModel
                .doStream(
                        history,
                        List.of(),
                        GenerateOptions.builder()
                                .additionalBodyParam("preserve_thinking", false)
                                .build())
                .blockLast();
        assertNoEncryptedContentAnywhere(captureRequestBody(server), "T+/1==", "T+/2==");

        // Call 3: defaultOptions and original history remain untouched
        enqueueEmptySse(server);
        streamingModel.doStream(history, List.of(), GenerateOptions.builder().build()).blockLast();
        com.fasterxml.jackson.databind.JsonNode req3 = captureRequestBody(server);
        assertEquals(
                "T+/1==",
                req3.path("input").path("messages").get(1).path("encrypted_content").asText());
        assertEquals(
                "T+/2==",
                req3.path("input").path("messages").get(4).path("encrypted_content").asText());
        assertEquals(
                "T+/1==",
                turn1Restored
                        .getFirstContentBlock(ThinkingBlock.class)
                        .getMetadata()
                        .get(DashScopeMessage.ENCRYPTED_CONTENT_METADATA_KEY));
        assertEquals(
                "T+/2==",
                turn2Restored
                        .getFirstContentBlock(ThinkingBlock.class)
                        .getMetadata()
                        .get(DashScopeMessage.ENCRYPTED_CONTENT_METADATA_KEY));

        server.shutdown();
    }

    @Test
    @DisplayName("EndpointType.TEXT positively replays encrypted_content on qwen4-max")
    void testExplicitTextEndpointReplaysEncryptedContent() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");
        enqueueEmptySse(server);

        DashScopeChatModel textModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .endpointType(EndpointType.TEXT)
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(true)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .build();
        List<Msg> history =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("u1").build())
                                .build(),
                        assistantHistoryWithEncrypted("S", "T+/text==", "A"),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("u2").build())
                                .build());

        textModel.doStream(history, List.of(), GenerateOptions.builder().build()).blockLast();
        com.fasterxml.jackson.databind.JsonNode req = captureRequestBody(server);
        assertEquals(1, countOccurrences(req.toString(), "T+/text=="), req.toString());
        assertEquals(
                "T+/text==",
                req.path("input").path("messages").get(1).path("encrypted_content").asText());
        assertEquals(
                "S", req.path("input").path("messages").get(1).path("reasoning_content").asText());

        server.shutdown();
    }

    @Test
    @DisplayName("Encrypted-only message survives JSON round-trip and replays without summary")
    void testEncryptedOnlyMessageRoundTripsWithoutReasoningContent() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");
        String sse =
                "data:"
                    + " {\"request_id\":\"r-eonly\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"encrypted_content\":\"T+/nosum==\"}}]}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-eonly\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"ok\"}]},\"finish_reason\":\"stop\"}]},\"usage\":{\"input_tokens\":4,\"output_tokens\":1}}\n\n"
                    + "data:"
                    + " {\"request_id\":\"r-eonly\",\"output\":{\"choices\":[]},\"usage\":{\"input_tokens\":10,\"output_tokens\":3}}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody(sse)
                        .setHeader("Content-Type", "text/event-stream"));

        DashScopeChatModel qwen4 =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(true)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .build();

        List<ChatResponse> chunks =
                qwen4.doStream(testMessages(), List.of(), GenerateOptions.builder().build())
                        .collectList()
                        .block();
        assertNotNull(chunks);
        captureRequestBody(server);

        ReasoningContext ctx = new ReasoningContext("assistant");
        chunks.forEach(ctx::processChunk);
        // Cumulative usage frames must keep the final frame values, not sum 4+10 or 1+3.
        assertEquals(10, ctx.getChatUsage().getInputTokens());
        assertEquals(3, ctx.getChatUsage().getOutputTokens());

        var codec = JsonUtils.getJsonCodec();
        Msg restored = codec.fromJson(codec.toJson(ctx.buildFinalMessage()), Msg.class);

        enqueueEmptySse(server);
        qwen4.doStream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(TextBlock.builder().text("u1").build())
                                        .build(),
                                restored,
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .content(TextBlock.builder().text("u2").build())
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().build())
                .blockLast();

        com.fasterxml.jackson.databind.JsonNode req = captureRequestBody(server);
        com.fasterxml.jackson.databind.JsonNode assistant =
                req.path("input").path("messages").get(1);
        assertFalse(assistant.has("reasoning_content"), req.toString());
        assertEquals("T+/nosum==", assistant.path("encrypted_content").asText());
        assertEquals(1, countOccurrences(req.toString(), "T+/nosum=="), req.toString());

        server.shutdown();
    }

    @Test
    @DisplayName("Same model handles concurrent enabled and disabled replay requests independently")
    void testConcurrentEnabledAndDisabledReplayRequestsOnSameModel() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String baseUrl = server.url("/").toString().replaceAll("/$", "");
        enqueueEmptySse(server);
        enqueueEmptySse(server);

        DashScopeChatModel sharedModel =
                DashScopeChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("qwen4-max")
                        .baseUrl(baseUrl)
                        .httpTransport(OkHttpTransport.builder().build())
                        .enableThinking(true)
                        .preserveThinking(true)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalBodyParam("thinking_display", "summarized")
                                        .build())
                        .build();

        Msg assistant = assistantHistoryWithEncrypted("S", "T+/conc==", "A");
        List<Msg> enabledHistory =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("enabled-call").build())
                                .build(),
                        assistant);
        List<Msg> disabledHistory =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("disabled-call").build())
                                .build(),
                        assistant);

        CompletableFuture<Void> f1 =
                CompletableFuture.runAsync(
                        () ->
                                sharedModel
                                        .doStream(
                                                enabledHistory,
                                                List.of(),
                                                GenerateOptions.builder().build())
                                        .blockLast());
        CompletableFuture<Void> f2 =
                CompletableFuture.runAsync(
                        () ->
                                sharedModel
                                        .doStream(
                                                disabledHistory,
                                                List.of(),
                                                GenerateOptions.builder()
                                                        .additionalBodyParam(
                                                                "preserve_thinking", false)
                                                        .build())
                                        .blockLast());
        CompletableFuture.allOf(f1, f2).get(10, TimeUnit.SECONDS);

        for (int i = 0; i < 2; i++) {
            com.fasterxml.jackson.databind.JsonNode req = captureRequestBody(server);
            String marker =
                    req.path("input")
                            .path("messages")
                            .get(0)
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText();
            if ("enabled-call".equals(marker)) {
                assertEquals(1, countOccurrences(req.toString(), "T+/conc=="), req.toString());
                assertEquals(
                        "T+/conc==",
                        req.path("input")
                                .path("messages")
                                .get(1)
                                .path("encrypted_content")
                                .asText());
            } else {
                assertEquals("disabled-call", marker, req.toString());
                assertNoEncryptedContentAnywhere(req, "T+/conc==");
            }
        }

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
