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
package io.agentscope.extensions.model.openai.compat.xai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.formatter.ResponseFormat;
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
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class XAIModelProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_KEY = "test-xai-key";
    private static final String TEXT_DELTA =
            """
            {"id":"xai-s1","object":"chat.completion.chunk",\
            "choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":null}]}
            """;

    @AfterEach
    void tearDown() {
        ModelRegistry.reset();
    }

    // --- supports / providerId ---

    @Test
    void providerIdIsXai() {
        assertEquals("xai", new XAIModelProvider().providerId());
    }

    @Test
    void supportsXaiModelIds() {
        XAIModelProvider provider = new XAIModelProvider();
        assertTrue(provider.supports("xai:grok-4.7"));
        assertTrue(provider.supports("xai:grok-4.3"));
        assertTrue(provider.supports("xai:grok-3-mini"));
        assertFalse(provider.supports(""));
        assertFalse(provider.supports("   "));
        assertFalse(provider.supports("xai:"));
        assertFalse(provider.supports("xai:   "));
        assertFalse(provider.supports("xai:\t"));
        assertFalse(provider.supports("openai:gpt-4o"));
        assertFalse(provider.supports("deepseek:deepseek-chat"));
        assertFalse(provider.supports(null));
    }

    @Test
    void createRejectsUnsupportedModelIds() {
        XAIModelProvider provider = new XAIModelProvider();
        ModelCreationContext context = ModelCreationContext.builder().apiKey(TEST_KEY).build();
        for (String unsupported :
                List.of("", "   ", "xai:", "xai:   ", "xai:\t", "grok-4.7", "openai:gpt-4o")) {
            assertThrows(IllegalArgumentException.class, () -> provider.create(unsupported));
            assertThrows(
                    IllegalArgumentException.class, () -> provider.create(unsupported, context));
        }
        assertThrows(IllegalArgumentException.class, () -> provider.create(null));
        assertThrows(IllegalArgumentException.class, () -> provider.create(null, context));
    }

    // --- apiKey resolution ---

    @Test
    void createWithoutApiKeyThrowsIllegalStateException() {
        XAIModelProvider provider = new XAIModelProvider();

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                provider.create(
                                        "xai:grok-4.7", ModelCreationContext.empty(), k -> null));
        assertTrue(ex.getMessage().contains("XAI_API_KEY"));
    }

    @Test
    void envFallbackUsesInjectedFunction() {
        Function<String, String> fakeEnv = k -> "XAI_API_KEY".equals(k) ? "env-key-123" : null;
        ModelCreationContext context = ModelCreationContext.empty();

        String resolved = XAIModelProvider.resolveApiKey(context, fakeEnv);
        assertEquals("env-key-123", resolved);
    }

    @Test
    void contextApiKeySkipsEnvLookup() {
        Function<String, String> fakeEnv = k -> fail("Unexpected environment lookup: " + k);
        ModelCreationContext context = ModelCreationContext.builder().apiKey("context-key").build();

        String resolved = XAIModelProvider.resolveApiKey(context, fakeEnv);
        assertEquals("context-key", resolved);
    }

    @Test
    void blankContextApiKeyFallsThroughToEnv() {
        Function<String, String> fakeEnv = k -> "XAI_API_KEY".equals(k) ? "env-key" : null;
        ModelCreationContext context = ModelCreationContext.builder().apiKey("   ").build();

        String resolved = XAIModelProvider.resolveApiKey(context, fakeEnv);
        assertEquals("env-key", resolved);
    }

    // --- baseUrl / stream defaults ---

    @Test
    void defaultBaseUrlIsOfficial() {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        new XAIModelProvider()
                .create("xai:grok-4.7", context).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("https://api.x.ai/v1/chat/completions", transport.request.getUrl());
    }

    @Test
    void customBaseUrlOverridesDefault() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), null, null).blockLast();

        assertEquals("https://proxy.example.com/v1/chat/completions", transport.request.getUrl());
    }

    @Test
    void customEndpointPathOverridesDefault() {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .endpointPath("/custom/completions")
                        .component(HttpTransport.class, transport)
                        .build();

        new XAIModelProvider()
                .create("xai:grok-4.7", context).stream(userMessages(), null, null)
                        .blockLast(Duration.ofSeconds(5));

        assertEquals("https://proxy.example.com/v1/custom/completions", transport.request.getUrl());
    }

    @Test
    void streamDefaultsToTrue() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(true, body.get("stream"));
        assertEquals(Map.of("include_usage", true), body.get("stream_options"));
    }

    @Test
    void streamCanBeDisabledViaContext() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(false, body.get("stream"));
    }

    // --- capability flags ---

    @Test
    void nativeStructuredOutputEnabledByDefault() {
        Model model = createDefault("xai:grok-4.7");
        assertTrue(model.supportsNativeStructuredOutput());
    }

    @Test
    void nativeStructuredOutputCanBeDisabledByOption() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .option("nativeStructuredOutput", false)
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertFalse(model.supportsNativeStructuredOutput());
    }

    @Test
    void nativeStructuredOutputCanBeEnabledOnCustomBaseUrlByOption() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .option("nativeStructuredOutput", true)
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertTrue(model.supportsNativeStructuredOutput());
        assertFalse(model.supportsToolChoiceSpecific());
    }

    @Test
    void supportsToolChoiceSpecificTrueForOfficialEndpoint() {
        Model model = createDefault("xai:grok-4.7");
        assertTrue(model.supportsToolChoiceSpecific());
    }

    @Test
    void officialCapabilitiesDefaultToFalseForCustomBaseUrl() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertFalse(model.supportsToolChoiceSpecific());
        assertFalse(model.supportsNativeStructuredOutput());
    }

    @Test
    void officialBaseUrlWithTrailingSlashEnablesBothCapabilities() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://api.x.ai/v1/")
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertTrue(model.supportsToolChoiceSpecific());
        assertTrue(model.supportsNativeStructuredOutput());
    }

    @Test
    void supportsToolChoiceSpecificCanBeOverriddenByOption() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .baseUrl("https://proxy.example.com/v1")
                        .option("supportsToolChoiceSpecific", true)
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertTrue(model.supportsToolChoiceSpecific());
    }

    // --- contextWindowSize ---

    @Test
    void knownGrokModelResolvesContextWindow() {
        Model model = createDefault("xai:grok-4.7");
        assertEquals(500_000, model.getContextWindowSize());
    }

    @Test
    void unknownModelResolvesToZero() {
        Model model = createDefault("xai:totally-unknown-model");
        assertEquals(0, model.getContextWindowSize());
    }

    @Test
    void explicitContextWindowSizeOptionOverrides() {
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .option("contextWindowSize", 128000)
                        .build();
        Model model = new XAIModelProvider().create("xai:grok-4.7", context);
        assertEquals(128000, model.getContextWindowSize());
    }

    // --- request body capture ---

    @Test
    void requestBodyContainsModelMessagesStream() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals("grok-4.7", body.get("model"));
        assertEquals(false, body.get("stream"));
        assertNotNull(body.get("messages"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertEquals("user", messages.get(0).get("role"));
    }

    @Test
    void requestBodyContainsReasoningEffort() throws Exception {
        GenerateOptions options = GenerateOptions.builder().reasoningEffort("high").build();
        Map<String, Object> body = requestBodyWithOptions(options);
        assertEquals("high", body.get("reasoning_effort"));
    }

    @Test
    void requestBodyContainsNamedToolChoice() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        List<ToolSchema> tools = List.of(weatherTool());
        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Specific("get_weather"))
                        .build();
        model.stream(userMessages(), tools, options).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(
                Map.of("type", "function", "function", Map.of("name", "get_weather")),
                body.get("tool_choice"));
    }

    @Test
    void requestBodyContainsJsonSchemaResponseFormat() throws Exception {
        Map<String, Object> schema =
                Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string")));
        ResponseFormat responseFormat =
                ResponseFormat.jsonSchema(
                        io.agentscope.core.formatter.JsonSchema.builder()
                                .name("test_schema")
                                .schema(schema)
                                .strict(true)
                                .build());
        GenerateOptions options = GenerateOptions.builder().responseFormat(responseFormat).build();

        Map<String, Object> body = requestBodyWithOptions(options);
        @SuppressWarnings("unchecked")
        Map<String, Object> rf = (Map<String, Object>) body.get("response_format");
        assertEquals("json_schema", rf.get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> jsonSchema = (Map<String, Object>) rf.get("json_schema");
        assertEquals("test_schema", jsonSchema.get("name"));
        assertEquals(true, jsonSchema.get("strict"));
        assertEquals(schema, jsonSchema.get("schema"));
    }

    @Test
    void requestBodyContainsToolsArray() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), List.of(weatherTool()), null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
        assertEquals(1, tools.size());
        assertEquals("function", tools.get(0).get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) tools.get(0).get("function");
        assertEquals("get_weather", fn.get("name"));
    }

    // --- non-streaming response parsing ---

    @Test
    void nonStreamingResponseParsesTextReasoningToolCallsUsage() {
        String responseJson =
                """
                {
                  "id": "xai-resp-1",
                  "object": "chat.completion",
                  "created": 1,
                  "model": "grok-4.7",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "reasoning_content": "Let me think...",
                      "content": "The answer is 42.",
                      "tool_calls": [{
                        "id": "call-1",
                        "type": "function",
                        "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"NY\\"}"}
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": {
                    "prompt_tokens": 100,
                    "completion_tokens": 50,
                    "total_tokens": 150,
                    "completion_tokens_details": {"reasoning_tokens": 30},
                    "prompt_tokens_details": {"cached_tokens": 10}
                  }
                }
                """;
        CapturingTransport transport = new CapturingTransport(responseJson);
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        ChatResponse response = model.stream(userMessages(), null, null).blockLast();

        assertNotNull(response);
        assertEquals("xai-resp-1", response.getId());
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
        assertEquals(Map.of("city", "NY"), toolCall.getInput());
        assertNotNull(response.getUsage());
        assertEquals(100, response.getUsage().getInputTokens());
        assertEquals(50, response.getUsage().getOutputTokens());
        assertEquals(30, response.getUsage().getReasoningTokens());
        assertEquals(10, response.getUsage().getCachedTokens());
    }

    // --- streaming response ---

    @Test
    void streamingAssemblesDeltasAndFinalUsage() {
        Flux<String> sse =
                Flux.just(
                                "{\"id\":\"xai-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Thinking\"},\"finish_reason\":null}]}",
                                TEXT_DELTA,
                                "{\"id\":\"xai-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                                    + " world\"},\"finish_reason\":null}]}",
                                "{\"id\":\"xai-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                                "{\"id\":\"xai-s1\",\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15,\"completion_tokens_details\":{\"reasoning_tokens\":2}}}",
                                "[DONE]")
                        .concatWith(Flux.never());
        StreamingTransport transport = new StreamingTransport(sse);
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey(TEST_KEY)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        StepVerifier.create(model.stream(userMessages(), null, null).collectList())
                .assertNext(
                        responses -> {
                            String text =
                                    responses.stream()
                                            .flatMap(response -> response.getContent().stream())
                                            .filter(TextBlock.class::isInstance)
                                            .map(TextBlock.class::cast)
                                            .map(TextBlock::getText)
                                            .collect(Collectors.joining());
                            assertEquals("Hello world", text);
                            ChatResponse last = responses.get(responses.size() - 1);
                            assertNotNull(last.getUsage());
                            assertEquals(10, last.getUsage().getInputTokens());
                            assertEquals(5, last.getUsage().getOutputTokens());
                            assertEquals(2, last.getUsage().getReasoningTokens());
                        })
                .expectComplete()
                .verify(Duration.ofSeconds(5));
    }

    // --- tool result continuation ---

    @Test
    void toolResultContinuationProducesRoleToolWithCallId() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);

        Msg assistantWithToolCall =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call-1")
                                                .name("get_weather")
                                                .input(Map.of("city", "NY"))
                                                .content("{\"city\":\"NY\"}")
                                                .build()))
                        .build();
        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call-1")
                                                .name("get_weather")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Sunny, 25C")
                                                                        .build()))
                                                .build()))
                        .build();

        model.stream(List.of(assistantWithToolCall, toolResult), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        Map<String, Object> toolMsg =
                messages.stream()
                        .filter(m -> "tool".equals(m.get("role")))
                        .findFirst()
                        .orElseThrow();
        assertEquals("call-1", toolMsg.get("tool_call_id"));
    }

    // --- error propagation ---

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

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);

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

    // --- cancellation ---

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

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);

        StepVerifier.create(model.stream(userMessages(), null, null))
                .expectNextCount(1)
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        assertTrue(transportCancelled.await(5, TimeUnit.SECONDS));
    }

    // --- SPI resolve ---

    @Test
    void modelRegistryFindsXaiProviderFromServiceLoader() {
        assertTrue(ModelRegistry.canResolve("xai:grok-4.7"));
    }

    @Test
    void modelRegistryResolveCreatesModel() {
        ModelCreationContext context = ModelCreationContext.builder().apiKey(TEST_KEY).build();
        Model model = ModelRegistry.resolve("xai:grok-4.7", context);
        assertNotNull(model);
        assertEquals("grok-4.7", model.getModelName());
        assertTrue(model instanceof OpenAIChatModel);
    }

    // --- helpers ---

    private static Model createDefault(String modelId) {
        ModelCreationContext context = ModelCreationContext.builder().apiKey(TEST_KEY).build();
        return new XAIModelProvider().create(modelId, context);
    }

    private static Map<String, Object> requestBodyWithOptions(GenerateOptions options)
            throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey(TEST_KEY).stream(false)
                        .component(HttpTransport.class, transport)
                        .component(GenerateOptions.class, options)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel) new XAIModelProvider().create("xai:grok-4.7", context);
        model.stream(userMessages(), null, null).blockLast();
        return parseBody(transport.request.getBody());
    }

    private static List<Msg> userMessages() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Hello").build()))
                        .build());
    }

    private static ToolSchema weatherTool() {
        return ToolSchema.builder()
                .name("get_weather")
                .description("Get weather for a city")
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
                    {"id":"xai-test","object":"chat.completion","created":1,"model":"grok-4.7",\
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
