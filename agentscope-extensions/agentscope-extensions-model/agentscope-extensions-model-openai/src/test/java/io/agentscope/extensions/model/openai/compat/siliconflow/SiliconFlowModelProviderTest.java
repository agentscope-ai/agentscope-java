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
package io.agentscope.extensions.model.openai.compat.siliconflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

@Tag("unit")
@DisplayName("SiliconFlowModelProvider Unit Tests")
class SiliconFlowModelProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_KEY = "pk-test-siliconflow-key";
    private static final String DEEPSEEK_MODEL_ID = "siliconflow:deepseek-ai/DeepSeek-V4-Flash";
    private static final String DEEPSEEK_BARE_MODEL = "deepseek-ai/DeepSeek-V4-Flash";
    private static final String QWEN_MODEL_ID = "siliconflow:Qwen/Qwen3-32B";
    private static final String PRO_QWEN_MODEL_ID = "siliconflow:Pro/Qwen/Qwen3-32B";

    private static final String TEXT_DELTA =
            """
            {"id":"sf-s1","object":"chat.completion.chunk",\
            "choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":null}]}
            """;

    @AfterEach
    void tearDown() {
        ModelRegistry.reset();
    }

    // --- supports / providerId / bare model name ---

    @Test
    void providerIdIsSiliconFlow() {
        assertEquals("siliconflow", new SiliconFlowModelProvider().providerId());
    }

    @Test
    void supportsSiliconFlowModelIds() {
        SiliconFlowModelProvider provider = new SiliconFlowModelProvider();
        assertTrue(provider.supports(DEEPSEEK_MODEL_ID));
        assertTrue(provider.supports(PRO_QWEN_MODEL_ID));
        assertTrue(provider.supports(QWEN_MODEL_ID));
        assertFalse(provider.supports(null));
        assertFalse(provider.supports(""));
        assertFalse(provider.supports("   "));
        assertFalse(provider.supports("siliconflow:"));
        assertFalse(provider.supports("siliconflow:   "));
        assertFalse(provider.supports("siliconflow:\t"));
        assertFalse(provider.supports("siliconflow:\u3000"));
        assertFalse(provider.supports("openai:gpt-4"));
        assertFalse(provider.supports("deepseek:deepseek-chat"));
    }

    @Test
    void createRejectsUnsupportedModelIds() {
        SiliconFlowModelProvider provider = new SiliconFlowModelProvider();
        ModelCreationContext context = ModelCreationContext.builder().apiKey(TEST_KEY).build();
        for (String unsupported :
                List.of(
                        "",
                        "   ",
                        "siliconflow:",
                        "siliconflow:   ",
                        "siliconflow:\t",
                        "siliconflow:\u3000",
                        "openai:gpt-4")) {
            assertThrows(IllegalArgumentException.class, () -> provider.create(unsupported));
            assertThrows(
                    IllegalArgumentException.class, () -> provider.create(unsupported, context));
        }
        assertThrows(IllegalArgumentException.class, () -> provider.create(null));
        assertThrows(IllegalArgumentException.class, () -> provider.create(null, context));
    }

    @Test
    void sendsBareSlashNamespacedModelName() throws Exception {
        for (String[] pair :
                List.of(
                        new String[] {DEEPSEEK_MODEL_ID, DEEPSEEK_BARE_MODEL},
                        new String[] {PRO_QWEN_MODEL_ID, "Pro/Qwen/Qwen3-32B"})) {
            CapturingTransport transport = new CapturingTransport();
            ModelCreationContext context =
                    ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                            .component(HttpTransport.class, transport)
                            .build();

            new SiliconFlowModelProvider()
                    .create(pair[0], context, k -> null).stream(userMessages(), null, null)
                            .blockLast(Duration.ofSeconds(5));

            Map<String, Object> body = parseBody(transport.request.getBody());
            assertEquals(pair[1], body.get("model"));
        }
    }

    // --- API key resolution (prefix-agnostic) ---

    @Test
    void acceptsPkAndSkApiKeysVerbatim() {
        for (String key : List.of("pk-new-format-123456", "sk-legacy-format-654321")) {
            CapturingTransport transport = new CapturingTransport();
            ModelCreationContext context =
                    ModelCreationContext.builder().apiKey(key).stream(false)
                            .component(HttpTransport.class, transport)
                            .build();

            new SiliconFlowModelProvider()
                    .create(DEEPSEEK_MODEL_ID, context, k -> null).stream(
                                    userMessages(), null, null)
                            .blockLast(Duration.ofSeconds(5));

            assertEquals("Bearer " + key, headerValue(transport.request, "Authorization"));
        }
    }

    @Test
    void envFallbackUsedForApiKeyEndToEnd() {
        CapturingTransport transport = new CapturingTransport();
        Function<String, String> fakeEnv =
                k -> "SILICONFLOW_API_KEY".equals(k) ? "sk-env-fallback" : null;
        ModelCreationContext context =
                ModelCreationContext.builder().stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        assertEquals("sk-env-fallback", SiliconFlowModelProvider.resolveApiKey(context, fakeEnv));

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, context, fakeEnv).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("Bearer sk-env-fallback", headerValue(transport.request, "Authorization"));
    }

    @Test
    void contextApiKeyOverridesEnvAndSkipsLookup() {
        Function<String, String> fakeEnv = k -> fail("Unexpected environment lookup: " + k);
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey("pk-context-key").build();

        assertEquals("pk-context-key", SiliconFlowModelProvider.resolveApiKey(context, fakeEnv));
    }

    @Test
    void blankContextApiKeyFallsThroughToEnv() {
        Function<String, String> fakeEnv =
                k -> "SILICONFLOW_API_KEY".equals(k) ? "pk-env-key" : null;
        ModelCreationContext context = ModelCreationContext.builder().apiKey("   ").build();

        assertEquals("pk-env-key", SiliconFlowModelProvider.resolveApiKey(context, fakeEnv));
    }

    @Test
    void missingApiKeyThrowsIllegalStateNamingEnvVar() {
        SiliconFlowModelProvider provider = new SiliconFlowModelProvider();

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                provider.create(
                                        DEEPSEEK_MODEL_ID,
                                        ModelCreationContext.empty(),
                                        k -> null));
        assertTrue(ex.getMessage().contains("SILICONFLOW_API_KEY"));
    }

    @Test
    void unicodeBlankContextApiKeyFallsThroughToEnv() {
        CapturingTransport transport = new CapturingTransport();
        Function<String, String> fakeEnv =
                k -> "SILICONFLOW_API_KEY".equals(k) ? "pk-env-fallback" : null;
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey("\u3000").stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        assertEquals("pk-env-fallback", SiliconFlowModelProvider.resolveApiKey(context, fakeEnv));

        new SiliconFlowModelProvider()
                .create(QWEN_MODEL_ID, context, fakeEnv).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("Bearer pk-env-fallback", headerValue(transport.request, "Authorization"));
    }

    @Test
    void unicodeBlankApiKeyInContextAndEnvThrowsIllegalState() {
        SiliconFlowModelProvider provider = new SiliconFlowModelProvider();
        ModelCreationContext context = ModelCreationContext.builder().apiKey("\u3000").build();

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                provider.create(
                                        QWEN_MODEL_ID,
                                        context,
                                        k -> "SILICONFLOW_API_KEY".equals(k) ? "\u3000" : null));
        assertTrue(ex.getMessage().contains("SILICONFLOW_API_KEY"));
    }

    @Test
    void unicodeBlankBaseUrlFallsThroughToEnvAndDefault() {
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).baseUrl("\u3000").build();

        assertEquals(
                "https://api.siliconflow.com/v1",
                SiliconFlowModelProvider.resolveBaseUrl(
                        context,
                        k ->
                                "SILICONFLOW_BASE_URL".equals(k)
                                        ? "https://api.siliconflow.com/v1"
                                        : null));
        assertEquals(
                SiliconFlowModelProvider.DEFAULT_BASE_URL,
                SiliconFlowModelProvider.resolveBaseUrl(
                        context, k -> "SILICONFLOW_BASE_URL".equals(k) ? "\u3000" : null));
    }

    // --- baseUrl / endpointPath / stream ---

    @Test
    void defaultBaseUrlIsChinaEndpoint() {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, context, k -> null).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("https://api.siliconflow.cn/v1/chat/completions", transport.request.getUrl());
    }

    @Test
    void envBaseUrlOverridesDefaultForInternationalEndpoint() {
        CapturingTransport transport = new CapturingTransport();
        Function<String, String> fakeEnv =
                k -> "SILICONFLOW_BASE_URL".equals(k) ? "https://api.siliconflow.com/v1" : null;
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, context, fakeEnv).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("https://api.siliconflow.com/v1/chat/completions", transport.request.getUrl());
    }

    @Test
    void contextBaseUrlAndEndpointPathOverrideEnv() {
        CapturingTransport transport = new CapturingTransport();
        Function<String, String> fakeEnv =
                k -> {
                    if ("SILICONFLOW_BASE_URL".equals(k)) {
                        fail("Unexpected SILICONFLOW_BASE_URL lookup when context baseUrl is set");
                    }
                    return null;
                };
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .endpointPath("/custom/completions")
                        .component(HttpTransport.class, transport)
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, context, fakeEnv).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("https://proxy.example.com/v1/custom/completions", transport.request.getUrl());
    }

    @Test
    void streamDefaultsToTrueWithIncludeUsageAndCanBeDisabled() throws Exception {
        CapturingTransport streamTransport = new CapturingTransport();
        ModelCreationContext defaultCtx =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, streamTransport)
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, defaultCtx, k -> null).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        Map<String, Object> streamBody = parseBody(streamTransport.request.getBody());
        assertEquals(true, streamBody.get("stream"));
        assertEquals(Map.of("include_usage", true), streamBody.get("stream_options"));

        CapturingTransport nonStreamTransport = new CapturingTransport();
        ModelCreationContext nonStreamCtx =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, nonStreamTransport)
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, nonStreamCtx, k -> null).stream(
                                userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        Map<String, Object> nonStreamBody = parseBody(nonStreamTransport.request.getBody());
        assertEquals(false, nonStreamBody.get("stream"));
    }

    // --- enable_thinking / reasoning options ---

    @Test
    void enableThinkingMapsToTopLevelBooleanAndOmitsWhenUnset() throws Exception {
        Map<String, Object> enabledBody = captureRequest(true, null);
        assertEquals(true, enabledBody.get("enable_thinking"));

        Map<String, Object> disabledBody = captureRequest(false, null);
        assertEquals(false, disabledBody.get("enable_thinking"));

        Map<String, Object> unsetBody = captureRequest(null, null);
        assertFalse(unsetBody.containsKey("enable_thinking"));
    }

    @Test
    void callerEnableThinkingParamOverridesContextFlag() throws Exception {
        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam("enable_thinking", false)
                        .thinkingBudget(1024)
                        .reasoningEffort("medium")
                        .build();

        Map<String, Object> body = captureRequest(true, options);
        assertEquals(false, body.get("enable_thinking"));
        assertEquals(1024, body.get("thinking_budget"));
        assertEquals("medium", body.get("reasoning_effort"));
    }

    // --- SiliconFlowFormatter wiring & custom Formatter override ---

    @Test
    void defaultFormatterOmitsStrictMapsMaxTokensAndJoinsThinkingBlocks() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .component(
                                GenerateOptions.class,
                                GenerateOptions.builder().maxCompletionTokens(1024).build())
                        .build();

        Model model = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, context, k -> null);

        Msg assistantWithThinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("A").build(),
                                        ThinkingBlock.builder().thinking("B").build(),
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("get_weather")
                                                .input(Map.of("city", "BJ"))
                                                .content("{\"city\":\"BJ\"}")
                                                .build()))
                        .build();
        Msg assistantWithoutThinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(List.of(TextBlock.builder().text("plain").build()))
                        .build();

        model.stream(
                        List.of(assistantWithThinking, assistantWithoutThinking),
                        List.of(strictWeatherTool()),
                        null)
                .blockLast(Duration.ofSeconds(5));

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(1024, body.get("max_tokens"));
        assertFalse(body.containsKey("max_completion_tokens"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
        @SuppressWarnings("unchecked")
        Map<String, Object> function = (Map<String, Object>) tools.get(0).get("function");
        assertFalse(function.containsKey("strict"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertEquals("A\nB", messages.get(0).get("reasoning_content"));
        assertTrue(messages.get(0).containsKey("tool_calls"));
        assertFalse(messages.get(1).containsKey("reasoning_content"));
    }

    @Test
    void customFormatterComponentOverridesDefault() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .component(Formatter.class, new DeepSeekFormatter())
                        .build();

        Model model = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, context, k -> null);
        Msg assistantWithoutThinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(List.of(TextBlock.builder().text("plain").build()))
                        .build();

        model.stream(List.of(assistantWithoutThinking), null, null)
                .blockLast(Duration.ofSeconds(5));

        Map<String, Object> body = parseBody(transport.request.getBody());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        // DeepSeekFormatter backfills empty reasoning_content, proving the default was overridden.
        assertEquals("", messages.get(0).get("reasoning_content"));
    }

    // --- conservative capability defaults & opt-in ---

    @Test
    void capabilityDefaultsAreFalseOnDefaultAndCustomEndpoints() {
        Model defaultModel =
                new SiliconFlowModelProvider()
                        .create(
                                DEEPSEEK_MODEL_ID,
                                ModelCreationContext.builder().apiKey(TEST_KEY).build(),
                                k -> null);
        assertFalse(defaultModel.supportsNativeStructuredOutput());
        assertFalse(defaultModel.supportsToolChoiceSpecific());

        Model customModel =
                new SiliconFlowModelProvider()
                        .create(
                                DEEPSEEK_MODEL_ID,
                                ModelCreationContext.builder()
                                        .apiKey(TEST_KEY)
                                        .baseUrl("https://api.siliconflow.com/v1")
                                        .build(),
                                k -> null);
        assertFalse(customModel.supportsNativeStructuredOutput());
        assertFalse(customModel.supportsToolChoiceSpecific());
    }

    @Test
    void capabilitiesCanBeOptedInViaContextOptions() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .option("nativeStructuredOutput", true)
                        .option("supportsToolChoiceSpecific", true)
                        .build();

        Model model = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, context, k -> null);
        assertTrue(model.supportsNativeStructuredOutput());
        assertTrue(model.supportsToolChoiceSpecific());
    }

    // --- non-streaming & streaming SSE parsing ---

    @Test
    void nonStreamingResponseParsesReasoningTextToolCallsAndUsage() {
        String responseJson =
                """
                {
                  "id": "sf-resp-1",
                  "object": "chat.completion",
                  "created": 1,
                  "model": "deepseek-ai/DeepSeek-V4-Flash",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "reasoning_content": "Let me think...",
                      "content": "The answer is 42.",
                      "tool_calls": [{
                        "id": "call-1",
                        "type": "function",
                        "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"SH\\"}"}
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": {
                    "prompt_tokens": 100,
                    "completion_tokens": 50,
                    "total_tokens": 150,
                    "completion_tokens_details": {"reasoning_tokens": 20},
                    "prompt_tokens_details": {"cached_tokens": 12}
                  }
                }
                """;
        CapturingTransport transport = new CapturingTransport(responseJson);
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        ChatResponse response =
                new SiliconFlowModelProvider()
                        .create(DEEPSEEK_MODEL_ID, context, k -> null).stream(
                                        userMessages(), null, null)
                                .blockLast(Duration.ofSeconds(5));

        assertNotNull(response);
        assertEquals("sf-resp-1", response.getId());
        assertEquals("tool_calls", response.getFinishReason());
        assertEquals(
                "Let me think...",
                response.getContent().stream()
                        .filter(ThinkingBlock.class::isInstance)
                        .map(ThinkingBlock.class::cast)
                        .findFirst()
                        .orElseThrow()
                        .getThinking());
        assertEquals(
                "The answer is 42.",
                response.getContent().stream()
                        .filter(TextBlock.class::isInstance)
                        .map(TextBlock.class::cast)
                        .findFirst()
                        .orElseThrow()
                        .getText());
        ToolUseBlock toolCall =
                response.getContent().stream()
                        .filter(ToolUseBlock.class::isInstance)
                        .map(ToolUseBlock.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals("call-1", toolCall.getId());
        assertEquals("get_weather", toolCall.getName());
        assertEquals(Map.of("city", "SH"), toolCall.getInput());
        assertNotNull(response.getUsage());
        assertEquals(100, response.getUsage().getInputTokens());
        assertEquals(50, response.getUsage().getOutputTokens());
        assertEquals(20, response.getUsage().getReasoningTokens());
        assertEquals(12, response.getUsage().getCachedTokens());
    }

    @Test
    void streamingAbsorbsUsageOnlyTailAndAssemblesReasoningAndContent() {
        Flux<String> sse =
                Flux.just(
                        "{\"id\":\"sf-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Plan\"},\"finish_reason\":null}]}",
                        TEXT_DELTA,
                        "{\"id\":\"sf-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":10,\"total_tokens\":40,\"completion_tokens_details\":{\"reasoning_tokens\":4}}}",
                        "[DONE]");
        StreamingTransport transport = new StreamingTransport(sse);
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        List<ChatResponse> chunks =
                new SiliconFlowModelProvider()
                        .create(DEEPSEEK_MODEL_ID, context, k -> null).stream(
                                        userMessages(), null, null)
                                .collectList()
                                .block(Duration.ofSeconds(5));

        assertNotNull(chunks);
        assertEquals(3, chunks.size());

        ReasoningContext ctx = new ReasoningContext("assistant");
        assertEquals(1, ctx.processChunk(chunks.get(0)).size());
        assertEquals(1, ctx.processChunk(chunks.get(1)).size());
        assertTrue(ctx.processChunk(chunks.get(2)).isEmpty());

        Msg finalMsg = ctx.buildFinalMessage();
        assertEquals("Plan", finalMsg.getContentBlocks(ThinkingBlock.class).get(0).getThinking());
        assertEquals("Hello", finalMsg.getTextContent());
        assertNotNull(finalMsg.getUsage());
        assertEquals(30, finalMsg.getUsage().getInputTokens());
        assertEquals(10, finalMsg.getUsage().getOutputTokens());
        assertEquals(4, finalMsg.getUsage().getReasoningTokens());
    }

    @Test
    void streamingWithoutUsageKeepsUsageNull() {
        Flux<String> sse =
                Flux.just(
                        TEXT_DELTA,
                        "{\"id\":\"sf-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                        "[DONE]");
        StreamingTransport transport = new StreamingTransport(sse);
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        List<ChatResponse> chunks =
                new SiliconFlowModelProvider()
                        .create(DEEPSEEK_MODEL_ID, context, k -> null).stream(
                                        userMessages(), null, null)
                                .collectList()
                                .block(Duration.ofSeconds(5));

        assertNotNull(chunks);
        ReasoningContext ctx = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            ctx.processChunk(chunk);
        }
        assertNull(ctx.getChatUsage());
        assertNull(ctx.buildFinalMessage().getUsage());
    }

    @Test
    void fragmentedStreamedToolCallsAccumulateAndReplayWithToolCallId() throws Exception {
        String first =
                "{\"id\":\"sf-t1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}";
        String second =
                "{\"id\":\"sf-t1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"ty\\\":\\\"BJ\\\"}\"}}]}}]}";
        String finish =
                "{\"id\":\"sf-t1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{},\"finish_reason\":\"tool_calls\"}]}";

        StreamingTransport streamTransport =
                new StreamingTransport(Flux.just(first, second, finish, "[DONE]"));
        ModelCreationContext streamContext =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, streamTransport)
                        .build();

        List<ChatResponse> chunks =
                new SiliconFlowModelProvider()
                        .create(DEEPSEEK_MODEL_ID, streamContext, k -> null).stream(
                                        userMessages(), List.of(strictWeatherTool()), null)
                                .collectList()
                                .block(Duration.ofSeconds(5));

        assertNotNull(chunks);
        ReasoningContext ctx = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            ctx.processChunk(chunk);
        }
        Msg assistantMsg = ctx.buildFinalMessage();
        List<ToolUseBlock> calls = assistantMsg.getContentBlocks(ToolUseBlock.class);
        assertEquals(1, calls.size());
        assertEquals("call_1", calls.get(0).getId());
        assertEquals("get_weather", calls.get(0).getName());
        assertEquals("{\"city\":\"BJ\"}", calls.get(0).getContent());

        // Follow-up round replays assistant tool_calls and tool role message with matching id.
        CapturingTransport replayTransport = new CapturingTransport();
        ModelCreationContext replayContext =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, replayTransport)
                        .build();
        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_1")
                                                .name("get_weather")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Sunny, 25C")
                                                                        .build()))
                                                .build()))
                        .build();

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, replayContext, k -> null).stream(
                                List.of(assistantMsg, toolResult),
                                List.of(strictWeatherTool()),
                                null)
                        .blockLast(Duration.ofSeconds(5));

        Map<String, Object> body = parseBody(replayTransport.request.getBody());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertTrue(messages.get(0).containsKey("tool_calls"));
        assertEquals("tool", messages.get(1).get("role"));
        assertEquals("call_1", messages.get(1).get("tool_call_id"));
    }

    // --- error propagation & cancellation ---

    @Test
    void http429ErrorPropagates() {
        HttpTransport errorTransport =
                new HttpTransport() {
                    @Override
                    public HttpResponse execute(HttpRequest request) {
                        return HttpResponse.builder()
                                .statusCode(429)
                                .body(
                                        "{\"error\":{\"message\":\"Rate"
                                                + " limited\",\"code\":\"rate_limit\"}}")
                                .build();
                    }

                    @Override
                    public Flux<String> stream(HttpRequest request) {
                        throw new UnsupportedOperationException("non-streaming only");
                    }

                    @Override
                    public void close() {}
                };
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, errorTransport)
                        .build();

        Model model = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, context, k -> null);

        StepVerifier.create(model.stream(userMessages(), null, null))
                .expectErrorSatisfies(
                        error -> {
                            ModelException modelError =
                                    assertInstanceOf(ModelException.class, error);
                            ModelHttpException httpError =
                                    assertInstanceOf(
                                            ModelHttpException.class, modelError.getCause());
                            assertEquals(429, httpError.getStatusCode());
                        })
                .verify(Duration.ofSeconds(5));
    }

    @Test
    void cancellationPropagatesToTransport() throws InterruptedException {
        CountDownLatch transportCancelled = new CountDownLatch(1);
        HttpTransport slowTransport =
                new StreamingTransport(
                        Flux.just(TEXT_DELTA)
                                .concatWith(Flux.never())
                                .doOnCancel(transportCancelled::countDown));
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, slowTransport)
                        .build();

        Model model = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, context, k -> null);

        StepVerifier.create(model.stream(userMessages(), null, null))
                .expectNextCount(1)
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        assertTrue(transportCancelled.await(5, TimeUnit.SECONDS));
    }

    // --- SPI discovery ---

    @Test
    void modelRegistryResolvesSiliconFlowFromServiceLoader() {
        assertTrue(ModelRegistry.canResolve(DEEPSEEK_MODEL_ID));

        ModelCreationContext context = ModelCreationContext.builder().apiKey(TEST_KEY).build();
        Model model = ModelRegistry.resolve(DEEPSEEK_MODEL_ID, context);
        assertNotNull(model);
        assertEquals(DEEPSEEK_BARE_MODEL, model.getModelName());
        assertInstanceOf(OpenAIChatModel.class, model);
    }

    @Test
    void modelRegistryResolveMissingKeyWrapsIllegalStateInIllegalArgumentViaSpi() {
        String envKey = System.getenv("SILICONFLOW_API_KEY");
        Assumptions.assumeTrue(
                envKey == null || envKey.isBlank(),
                "SILICONFLOW_API_KEY is set in the environment");

        IllegalArgumentException noContextEx =
                assertThrows(
                        IllegalArgumentException.class, () -> ModelRegistry.resolve(QWEN_MODEL_ID));
        assertTrue(noContextEx.getMessage().contains("SILICONFLOW_API_KEY"));
        IllegalStateException noContextCause =
                assertInstanceOf(IllegalStateException.class, noContextEx.getCause());
        assertTrue(noContextCause.getMessage().contains("SILICONFLOW_API_KEY"));

        ModelCreationContext blankKeyCtx = ModelCreationContext.builder().apiKey("\u3000").build();
        IllegalArgumentException blankKeyEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ModelRegistry.resolve(QWEN_MODEL_ID, blankKeyCtx));
        assertTrue(blankKeyEx.getMessage().contains("SILICONFLOW_API_KEY"));
        IllegalStateException blankKeyCause =
                assertInstanceOf(IllegalStateException.class, blankKeyEx.getCause());
        assertTrue(blankKeyCause.getMessage().contains("SILICONFLOW_API_KEY"));
    }

    @Test
    void modelRegistryResolveMissingKeyWrapsIllegalStateInIllegalArgumentUnconditionally() {
        SiliconFlowModelProvider provider = new SiliconFlowModelProvider();
        ModelRegistry.registerFactory(
                "siliconflow:.+", (id, ctx) -> provider.create(id, ctx, k -> null));

        ModelCreationContext blankKeyCtx = ModelCreationContext.builder().apiKey("\u3000").build();
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ModelRegistry.resolve(QWEN_MODEL_ID, blankKeyCtx));
        assertTrue(ex.getMessage().contains("SILICONFLOW_API_KEY"));
        IllegalStateException cause = assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(cause.getMessage().contains("SILICONFLOW_API_KEY"));
    }

    // --- contextWindowSize auto-resolution ---

    @Test
    void resolvesContextWindowAutomaticallyAndSupportsOverride() {
        ModelCreationContext base = ModelCreationContext.builder().apiKey(TEST_KEY).build();

        Model deepseek = new SiliconFlowModelProvider().create(DEEPSEEK_MODEL_ID, base, k -> null);
        assertEquals(1_000_000, deepseek.getContextWindowSize());

        Model qwen = new SiliconFlowModelProvider().create(QWEN_MODEL_ID, base, k -> null);
        assertEquals(131_072, qwen.getContextWindowSize());

        Model unknown =
                new SiliconFlowModelProvider()
                        .create("siliconflow:custom/unknown-model", base, k -> null);
        assertEquals(0, unknown.getContextWindowSize());

        ModelCreationContext override =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .option("contextWindowSize", 65_536)
                        .build();
        Model overridden =
                new SiliconFlowModelProvider()
                        .create("siliconflow:custom/unknown-model", override, k -> null);
        assertEquals(65_536, overridden.getContextWindowSize());
    }

    // --- helpers ---

    private static Map<String, Object> captureRequest(
            Boolean enableThinking, GenerateOptions userOptions) throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext.Builder ctxBuilder =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport);
        if (enableThinking != null) {
            ctxBuilder.enableThinking(enableThinking);
        }
        if (userOptions != null) {
            ctxBuilder.component(GenerateOptions.class, userOptions);
        }

        new SiliconFlowModelProvider()
                .create(DEEPSEEK_MODEL_ID, ctxBuilder.build(), k -> null).stream(
                                userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));
        return parseBody(transport.request.getBody());
    }

    private static String headerValue(HttpRequest request, String name) {
        return request.getHeaders().entrySet().stream()
                .filter(entry -> name.equalsIgnoreCase(entry.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    private static List<Msg> userMessages() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Hello").build()))
                        .build());
    }

    private static ToolSchema strictWeatherTool() {
        return ToolSchema.builder()
                .name("get_weather")
                .description("Get weather for a city")
                .strict(true)
                .parameters(
                        Map.of(
                                "type", "object",
                                "properties", Map.of("city", Map.of("type", "string")),
                                "required", List.of("city")))
                .build();
    }

    private static Map<String, Object> parseBody(String body) throws Exception {
        return MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
    }

    private static final class CapturingTransport implements HttpTransport {
        private HttpRequest request;
        private final String responseBody;

        CapturingTransport() {
            this(
                    """
                    {"id":"sf-test","object":"chat.completion","created":1,\
                    "model":"deepseek-ai/DeepSeek-V4-Flash",\
                    "choices":[{"index":0,"message":{"role":"assistant","content":"pong"},\
                    "finish_reason":"stop"}],\
                    "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}\
                    """);
        }

        CapturingTransport(String responseBody) {
            this.responseBody = responseBody;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            this.request = request;
            return HttpResponse.builder().statusCode(200).body(responseBody).build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.request = request;
            return Flux.just(
                    responseBody
                            .replace("\"chat.completion\"", "\"chat.completion.chunk\"")
                            .replace("\"message\"", "\"delta\""),
                    "[DONE]");
        }

        @Override
        public void close() {}
    }

    private static final class StreamingTransport implements HttpTransport {
        private final Flux<String> sse;

        StreamingTransport(Flux<String> sse) {
            this.sse = sse;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            throw new UnsupportedOperationException("streaming only");
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            return sse;
        }

        @Override
        public void close() {}
    }
}
