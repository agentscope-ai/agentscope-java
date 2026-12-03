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
package io.agentscope.extensions.model.openai.compat.volcengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@DisplayName("VolcengineModelProvider Unit Tests")
class VolcengineModelProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MODEL_ID = "volcengine:doubao-seed-2-1-pro-260628";
    private static final String BARE_MODEL = "doubao-seed-2-1-pro-260628";

    @AfterEach
    void tearDown() {
        ModelRegistry.reset();
    }

    private static List<Msg> userMessages() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Reply with pong").build()))
                        .build());
    }

    private static Map<String, Object> parseBody(String body) throws Exception {
        return MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
    }

    // ---- resolution / flags ----

    @Test
    void returnsProviderId() {
        assertEquals("volcengine", new VolcengineModelProvider().providerId());
    }

    @Test
    void supportsAndRejectsIds() {
        VolcengineModelProvider provider = new VolcengineModelProvider();
        assertTrue(provider.supports(MODEL_ID));
        assertFalse(provider.supports("volcengine:"));
        assertFalse(provider.supports("volcengine:  "));
        assertFalse(provider.supports("openai:gpt-4"));
        assertFalse(provider.supports(null));
        assertThrows(IllegalArgumentException.class, () -> provider.create("volcengine:"));
        assertThrows(IllegalArgumentException.class, () -> provider.create("volcengine:  "));
        assertThrows(IllegalArgumentException.class, () -> provider.create("openai:gpt-4"));
        assertThrows(IllegalArgumentException.class, () -> provider.create(null));
    }

    @Test
    void missingKeyFailsClearly() {
        assumeTrue(System.getenv("VOLCENGINE_API_KEY") == null);
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> new VolcengineModelProvider().create(MODEL_ID));
        assertTrue(error.getMessage().contains("VOLCENGINE_API_KEY"));
    }

    @Test
    void envKeyFallback() throws Exception {
        String env = System.getenv("VOLCENGINE_API_KEY");
        assumeTrue(env != null && !env.isBlank());
        CapturingTransport transport = new CapturingTransport(completionJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder().stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        model.stream(userMessages(), null, null).blockLast();
        assertEquals("Bearer " + env, transport.request.getHeaders().get("Authorization"));
    }

    @Test
    void conservativeDefaultsAndOptIn() {
        ModelCreationContext base =
                ModelCreationContext.builder().apiKey("test-key").stream(false).build();
        Model conservative = new VolcengineModelProvider().create(MODEL_ID, base);
        assertFalse(conservative.supportsNativeStructuredOutput());
        assertFalse(conservative.supportsToolChoiceSpecific());

        ModelCreationContext optIn =
                ModelCreationContext.builder().apiKey("test-key").stream(false)
                        .option("nativeStructuredOutput", true)
                        .option("nativeStructuredOutputWithTools", false)
                        .option("contextWindowSize", 12345)
                        .option("supportsToolChoiceSpecific", true)
                        .build();
        Model enabled = new VolcengineModelProvider().create(MODEL_ID, optIn);
        assertTrue(enabled.supportsNativeStructuredOutput());
        assertFalse(enabled.supportsNativeStructuredOutputWithTools());
        assertTrue(enabled.observesProviderAttempts());
        assertEquals(12345, enabled.getContextWindowSize());
        assertTrue(enabled.supportsToolChoiceSpecific());
    }

    @Test
    void registersThroughServiceLoader() {
        assertTrue(ModelRegistry.canResolve(MODEL_ID));
    }

    // ---- captured request ----

    @Test
    void defaultEndpointAuthAndModel() throws Exception {
        CapturingTransport transport = new CapturingTransport(completionJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder().apiKey("test-key").stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        assertEquals(BARE_MODEL, model.getModelName());
        model.stream(userMessages(), null, null).blockLast();
        assertTrue(
                transport.request.getUrl().endsWith("/api/v3/chat/completions"),
                transport.request.getUrl());
        assertEquals("Bearer test-key", transport.request.getHeaders().get("Authorization"));
        assertEquals(BARE_MODEL, parseBody(transport.request.getBody()).get("model"));
    }

    @Test
    void readsLocalAudioAfterSubscription(@TempDir Path tempDir) throws Exception {
        Path audioFile = tempDir.resolve("spoken words.wav");
        Msg turn =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        new AudioBlock(
                                                new URLSource(
                                                        audioFile.toUri().toString(),
                                                        "audio/wav"))))
                        .build();
        CapturingTransport transport = new CapturingTransport(completionJson());
        VolcengineFormatter formatter =
                new VolcengineFormatter() {
                    @Override
                    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
                        assertFalse(Schedulers.isInNonBlockingThread());
                        return super.convertMessage(msg, hasMedia);
                    }
                };
        Model model =
                ModelRegistry.resolve(
                        MODEL_ID,
                        ModelCreationContext.builder().apiKey("test-key").stream(false)
                                .component(HttpTransport.class, transport)
                                .component(VolcengineFormatter.class, formatter)
                                .build());
        Flux<ChatResponse> response =
                Mono.fromCallable(() -> model.stream(List.of(turn), null, null))
                        .subscribeOn(Schedulers.parallel())
                        .block(Duration.ofSeconds(5));
        assertNull(transport.request);

        Files.writeString(audioFile, "audio");
        response.subscribeOn(Schedulers.parallel()).blockLast(Duration.ofSeconds(5));
        JsonNode audio =
                MAPPER.readTree(transport.request.getBody())
                        .at("/messages/0/content/0/input_audio");
        assertEquals(MAPPER.valueToTree(Map.of("format", "wav", "data", "YXVkaW8=")), audio);
    }

    @Test
    void contextOverridesEndpoint() throws Exception {
        CapturingTransport transport = new CapturingTransport(completionJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder()
                                        .apiKey("test-key")
                                        .baseUrl("https://ark.example.com")
                                        .endpointPath("/custom/chat")
                                        .stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        model.stream(userMessages(), null, null).blockLast();
        assertEquals("https://ark.example.com/custom/chat", transport.request.getUrl());
    }

    private CapturingTransport createWithThinking(Boolean enableThinking, GenerateOptions opts) {
        CapturingTransport transport = new CapturingTransport(completionJson());
        ModelCreationContext.Builder ctx =
                ModelCreationContext.builder().apiKey("test-key").stream(false)
                        .component(HttpTransport.class, transport);
        if (enableThinking != null) {
            ctx.enableThinking(enableThinking);
        }
        if (opts != null) {
            ctx.component(GenerateOptions.class, opts);
        }
        Model model = new VolcengineModelProvider().create(MODEL_ID, ctx.build());
        model.stream(userMessages(), null, null).blockLast();
        return transport;
    }

    @Test
    void thinkingMapping() throws Exception {
        assertEquals(
                Map.of("type", "enabled"),
                parseBody(createWithThinking(true, null).request.getBody()).get("thinking"));
        assertEquals(
                Map.of("type", "disabled"),
                parseBody(createWithThinking(false, null).request.getBody()).get("thinking"));
        assertFalse(
                parseBody(createWithThinking(null, null).request.getBody())
                        .containsKey("thinking"));
    }

    @Test
    void thinkingCallerFullOverrideWins() throws Exception {
        GenerateOptions opts =
                GenerateOptions.builder()
                        .additionalBodyParam("thinking", Map.of("type", "disabled"))
                        .build();
        assertEquals(
                Map.of("type", "disabled"),
                parseBody(createWithThinking(true, opts).request.getBody()).get("thinking"));
    }

    @Test
    void thinkingCallerPartialObjectReplacesDefault() throws Exception {
        GenerateOptions opts =
                GenerateOptions.builder()
                        .additionalBodyParam("thinking", Map.of("budget_tokens", 1024))
                        .build();
        Map<String, Object> thinking =
                (Map<String, Object>)
                        parseBody(createWithThinking(true, opts).request.getBody()).get("thinking");
        assertEquals(Map.of("budget_tokens", 1024), thinking);
        assertFalse(thinking.containsKey("type"));
    }

    @Test
    void reasoningEffortPassthroughAndOmission() throws Exception {
        GenerateOptions opts = GenerateOptions.builder().reasoningEffort("low").build();
        assertEquals(
                "low",
                parseBody(createWithThinking(null, opts).request.getBody())
                        .get("reasoning_effort"));
        assertFalse(
                parseBody(createWithThinking(null, null).request.getBody())
                        .containsKey("reasoning_effort"));
    }

    @Test
    void toolSchemaAndCallRoundTrip() throws Exception {
        CapturingTransport transport = new CapturingTransport(toolCallResponseJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder().apiKey("test-key").stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        ToolSchema schema =
                ToolSchema.builder()
                        .name("get_weather")
                        .description("weather")
                        .parameters(Map.of("type", "object"))
                        .build();
        ChatResponse response = model.stream(userMessages(), List.of(schema), null).blockLast();
        List<Map<String, Object>> tools =
                (List<Map<String, Object>>) parseBody(transport.request.getBody()).get("tools");
        assertEquals(
                List.of(
                        Map.of(
                                "type",
                                "function",
                                "function",
                                Map.of(
                                        "name", "get_weather",
                                        "description", "weather",
                                        "parameters", Map.of("type", "object")))),
                tools);
        ToolUseBlock call =
                assertInstanceOf(
                        ToolUseBlock.class,
                        response.getContent().stream()
                                .filter(b -> b instanceof ToolUseBlock)
                                .findFirst()
                                .orElseThrow());
        assertEquals("call_1", call.getId());
        assertEquals("get_weather", call.getName());
        assertEquals(Map.of("city", "BJ"), call.getInput());
    }

    @Test
    void multiRoundToolResultReplay() throws Exception {
        CapturingTransport transport = new CapturingTransport(completionJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder().apiKey("test-key").stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        Msg assistantTurn =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("get_weather")
                                                .input(Map.of("city", "BJ"))
                                                .content("{\"city\":\"BJ\"}")
                                                .build()))
                        .build();
        Msg toolTurn =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "call_1",
                                                "get_weather",
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("sunny")
                                                                .build()))))
                        .build();
        model.stream(List.of(assistantTurn, toolTurn), null, null).blockLast();
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) parseBody(transport.request.getBody()).get("messages");
        assertEquals("assistant", messages.get(0).get("role"));
        assertTrue(messages.get(0).containsKey("tool_calls"));
        assertEquals("tool", messages.get(1).get("role"));
        assertEquals("call_1", messages.get(1).get("tool_call_id"));
    }

    @Test
    void providerEndToEndMultiThinking() throws Exception {
        CapturingTransport transport = new CapturingTransport(completionJson());
        Model model =
                new VolcengineModelProvider()
                        .create(
                                MODEL_ID,
                                ModelCreationContext.builder().apiKey("test-key").stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        Msg history =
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
        model.stream(List.of(history), null, null).blockLast();
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) parseBody(transport.request.getBody()).get("messages");
        assertEquals("A\nB", messages.get(0).get("reasoning_content"));
        assertTrue(messages.get(0).containsKey("tool_calls"));
    }

    // ---- streaming ----

    private Model streamingModel(SseTransport transport) {
        return new VolcengineModelProvider()
                .create(
                        MODEL_ID,
                        ModelCreationContext.builder().apiKey("test-key").stream(true)
                                .component(HttpTransport.class, transport)
                                .build());
    }

    @Test
    void includeUsageRequested() throws Exception {
        SseTransport transport =
                new SseTransport(List.of(textDeltaJson("hi"), finishJson(), "[DONE]"));
        streamingModel(transport).stream(userMessages(), null, null).collectList().block();
        Map<String, Object> streamOptions =
                (Map<String, Object>) parseBody(transport.request.getBody()).get("stream_options");
        assertEquals(true, streamOptions.get("include_usage"));
    }

    @Test
    void usageOnlyTailAbsorbed() {
        SseTransport transport =
                new SseTransport(List.of(textDeltaJson("hi"), usageOnlyJson(100, 20), "[DONE]"));
        List<ChatResponse> chunks =
                streamingModel(transport).stream(userMessages(), null, null).collectList().block();
        ReasoningContext ctx = new ReasoningContext("assistant");
        assertEquals(2, chunks.size());
        assertEquals(1, ctx.processChunk(chunks.get(0)).size());
        assertTrue(ctx.processChunk(chunks.get(1)).isEmpty());
        Msg finalMsg = ctx.buildFinalMessage();
        assertEquals("hi", finalMsg.getTextContent());
        assertEquals(100, finalMsg.getUsage().getInputTokens());
        assertEquals(20, finalMsg.getUsage().getOutputTokens());
    }

    @Test
    void absentUsageStaysNull() {
        SseTransport transport =
                new SseTransport(List.of(textDeltaJson("hi"), finishJson(), "[DONE]"));
        List<ChatResponse> chunks =
                streamingModel(transport).stream(userMessages(), null, null).collectList().block();
        ReasoningContext ctx = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            ctx.processChunk(chunk);
        }
        assertNull(ctx.getChatUsage());
        assertNull(ctx.buildFinalMessage().getUsage());
    }

    @Test
    void streamedToolFragmentsAccumulate() {
        String first =
                "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"ci\"}}]}}]}";
        String second =
                "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"ty\\\":\\\"BJ\\\"}\"}}]}}]}";
        SseTransport transport =
                new SseTransport(List.of(first, second, toolFinishJson(), "[DONE]"));
        List<ChatResponse> chunks =
                streamingModel(transport).stream(userMessages(), null, null).collectList().block();
        ReasoningContext ctx = new ReasoningContext("assistant");
        for (ChatResponse chunk : chunks) {
            ctx.processChunk(chunk);
        }
        Msg finalMsg = ctx.buildFinalMessage();
        List<ToolUseBlock> calls = finalMsg.getContentBlocks(ToolUseBlock.class);
        assertEquals(1, calls.size());
        assertEquals("call_1", calls.get(0).getId());
        assertEquals("get_weather", calls.get(0).getName());
        assertEquals("{\"city\":\"BJ\"}", calls.get(0).getContent());
    }

    // ---- fixtures ----

    private static String completionJson() {
        return "{\"id\":\"ark-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\""
                + BARE_MODEL
                + "\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                + "\"content\":\"pong\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private static String toolCallResponseJson() {
        return "{\"id\":\"ark-2\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,"
                   + "\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\","
                   + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                   + "\"arguments\":\"{\\\"city\\\":\\\"BJ\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}";
    }

    private static String textDeltaJson(String text) {
        return "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"content\":\""
                + text
                + "\"}}]}";
    }

    private static String finishJson() {
        return "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}]}";
    }

    private static String toolFinishJson() {
        return "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"tool_calls\"}]}";
    }

    private static String usageOnlyJson(int prompt, int completion) {
        return "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[],"
                + "\"usage\":{\"prompt_tokens\":"
                + prompt
                + ",\"completion_tokens\":"
                + completion
                + ",\"total_tokens\":"
                + (prompt + completion)
                + "}}";
    }

    private static final class CapturingTransport implements HttpTransport {
        private final String responseBody;
        private HttpRequest request;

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
            return Flux.empty();
        }

        @Override
        public void close() {}
    }

    private static final class SseTransport implements HttpTransport {
        private final List<String> frames;
        private HttpRequest request;

        SseTransport(List<String> frames) {
            this.frames = frames;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            throw new UnsupportedOperationException("streaming test");
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.request = request;
            return Flux.fromIterable(frames);
        }

        @Override
        public void close() {}
    }
}
