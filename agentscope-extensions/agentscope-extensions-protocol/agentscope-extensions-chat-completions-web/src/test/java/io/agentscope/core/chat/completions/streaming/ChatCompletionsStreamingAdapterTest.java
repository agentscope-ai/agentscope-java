/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.chat.completions.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventSource;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import io.agentscope.core.chat.completions.model.ChatCompletionsRequest;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.FinishReason;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolEmitter;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

/**
 * Unit tests for {@link ChatCompletionsStreamingAdapter}.
 *
 * <p>These tests verify the adapter's behavior for converting agent events to streaming chunks.
 */
@DisplayName("ChatCompletionsStreamingAdapter Tests")
class ChatCompletionsStreamingAdapterTest {

    private ChatCompletionsStreamingAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new ChatCompletionsStreamingAdapter();
    }

    @Nested
    @DisplayName("Convert Event To Chunks Tests")
    class ConvertEventToChunksTests {

        @Test
        @DisplayName("Should convert text event to text chunk")
        void shouldConvertTextEventToTextChunk() {
            Msg msg =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(TextBlock.builder().text("Hello world").build())
                            .build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                assertEquals("req-123", chunk.getId());
                                assertEquals("gpt-4", chunk.getModel());
                                assertEquals("chat.completion.chunk", chunk.getObject());
                                assertNotNull(chunk.getChoices());
                                assertEquals(1, chunk.getChoices().size());
                                assertEquals(
                                        "Hello world",
                                        chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should convert tool call event to tool call chunk")
        void shouldConvertToolCallEventToToolCallChunk() {
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder()
                            .id("call-123")
                            .name("get_weather")
                            .input(Map.of("city", "Beijing"))
                            .build();

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolUseBlock).build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                assertNotNull(chunk.getChoices());
                                assertNotNull(chunk.getChoices().get(0).getDelta().getToolCalls());
                                assertEquals(
                                        1,
                                        chunk.getChoices().get(0).getDelta().getToolCalls().size());
                                assertEquals(
                                        "call-123",
                                        chunk.getChoices()
                                                .get(0)
                                                .getDelta()
                                                .getToolCalls()
                                                .get(0)
                                                .getId());
                                assertEquals(
                                        "get_weather",
                                        chunk.getChoices()
                                                .get(0)
                                                .getDelta()
                                                .getToolCalls()
                                                .get(0)
                                                .getFunction()
                                                .getName());
                            })
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should convert event with text and tool calls to multiple chunks")
        void shouldConvertEventWithTextAndToolCallsToMultipleChunks() {
            TextBlock textBlock = TextBlock.builder().text("Let me check").build();
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder()
                            .id("call-456")
                            .name("calculate")
                            .input(Map.of("a", 1, "b", 2))
                            .build();

            Msg msg =
                    Msg.builder().role(MsgRole.ASSISTANT).content(textBlock, toolUseBlock).build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                // First chunk is text
                                assertEquals(
                                        "Let me check",
                                        chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .assertNext(
                            chunk -> {
                                // Second chunk is tool call
                                assertNotNull(chunk.getChoices().get(0).getDelta().getToolCalls());
                            })
                    .verifyComplete();
        }

        @Test
        @DisplayName("A last reasoning event is not the end of the agent run")
        void lastReasoningEventDoesNotFinishTheRun() {
            Msg msg =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(TextBlock.builder().text("Done").build())
                            .build();

            Event event = new Event(EventType.REASONING, msg, true); // isLast = true

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                // Text chunk
                                assertEquals(
                                        "Done", chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .verifyComplete();
        }

        @ParameterizedTest
        @CsvSource({
            "length,length",
            "content_filter,content_filter",
            "completed,stop",
            "interrupted,stop"
        })
        void emptyFinalReplyHasSameReasonInJsonAndStream(String reason, String expected) {
            Msg reply =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .metadata(Map.of(MessageMetadataKeys.FINISHED_REASON, reason))
                            .build();
            String jsonReason =
                    new ChatCompletionsResponseBuilder()
                            .buildResponse(new ChatCompletionsRequest(), reply, "req")
                            .getChoices()
                            .get(0)
                            .getFinishReason();
            assertEquals(expected, jsonReason);
            StepVerifier.create(
                            adapter.convertEventToChunks(
                                    new Event(EventType.AGENT_RESULT, reply, true), "req", "model"))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            jsonReason,
                                            chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @Test
        void standaloneResultIncludesReplyBeforeFinish() {
            Msg reply = Msg.builder().role(MsgRole.ASSISTANT).textContent("final reply").build();
            StepVerifier.create(
                            adapter.convertEventToChunks(
                                    new Event(EventType.AGENT_RESULT, reply, true), "req", "model"))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "final reply",
                                            chunk.getChoices().get(0).getDelta().getContent()))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "stop", chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should add finish chunk with tool_calls reason when has tool calls")
        void shouldAddFinishChunkWithToolCallsReasonWhenHasToolCalls() {
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder()
                            .id("call-789")
                            .name("search")
                            .input(Map.of("query", "test"))
                            .build();

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolUseBlock).build();

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(
                            new Event(EventType.AGENT_RESULT, msg, true), "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                // Tool call chunk
                                assertNotNull(chunk.getChoices().get(0).getDelta().getToolCalls());
                            })
                    .assertNext(
                            chunk -> {
                                // Finish chunk with tool_calls reason
                                assertEquals(
                                        "tool_calls", chunk.getChoices().get(0).getFinishReason());
                            })
                    .verifyComplete();
        }

        @Test
        void finalSummaryWithNoArgumentToolCallMatchesJson() {
            Msg reply =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    ToolUseBlock.builder()
                                            .id("id")
                                            .name("ping")
                                            .input(Map.of())
                                            .build())
                            .generateReason(GenerateReason.MAX_ITERATIONS)
                            .build();
            var json =
                    new ChatCompletionsResponseBuilder()
                            .convertMsgToChatMessage(reply)
                            .getToolCalls()
                            .get(0);
            StepVerifier.create(
                            adapter.convertEventToChunks(
                                    new Event(EventType.AGENT_RESULT, reply, true), "req", "model"))
                    .assertNext(
                            chunk -> {
                                var call =
                                        chunk.getChoices().get(0).getDelta().getToolCalls().get(0);
                                assertEquals(json.getId(), call.getId());
                                assertEquals(
                                        json.getFunction().getName(), call.getFunction().getName());
                                assertEquals(
                                        json.getFunction().getArguments(),
                                        call.getFunction().getArguments());
                            })
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "tool_calls",
                                            chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should return empty flux for null message")
        void shouldReturnEmptyFluxForNullMessage() {
            Event event = new Event(EventType.REASONING, null, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result).verifyComplete();
        }

        @Test
        @DisplayName("Should return empty flux for empty content")
        void shouldReturnEmptyFluxForEmptyContent() {
            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result).verifyComplete();
        }

        @Test
        @DisplayName("Should not extract tool calls from TOOL_RESULT events")
        void shouldNotExtractToolCallsFromToolResultEvents() {
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder().id("call-123").name("test").input(Map.of()).build();

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolUseBlock).build();

            // TOOL_RESULT event type - should not extract tool calls (ToolUseBlock)
            Event event = new Event(EventType.TOOL_RESULT, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            // Should return empty because no text content and tool calls are not extracted for
            // TOOL_RESULT (only ToolResultBlock is processed for TOOL_RESULT events)
            StepVerifier.create(result).verifyComplete();
        }

        @Test
        @DisplayName("Should extract tool result from TOOL_RESULT events")
        void shouldExtractToolResultFromToolResultEvents() {
            ToolResultBlock toolResultBlock =
                    ToolResultBlock.of(
                            "call-123",
                            "get_weather",
                            TextBlock.builder().text("Sunny, 25°C").build());

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolResultBlock).build();

            Event event = new Event(EventType.TOOL_RESULT, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                assertNotNull(chunk.getChoices());
                                assertEquals(1, chunk.getChoices().size());
                                // Tool results are now formatted as assistant content for streaming
                                // compatibility
                                assertEquals(
                                        "assistant",
                                        chunk.getChoices().get(0).getDelta().getRole());
                                assertEquals(
                                        "[Tool: get_weather] Sunny, 25°C",
                                        chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should handle multiple tool results in single event")
        void shouldHandleMultipleToolResultsInSingleEvent() {
            ToolResultBlock result1 =
                    ToolResultBlock.of(
                            "call-1", "tool_a", TextBlock.builder().text("Result A").build());
            ToolResultBlock result2 =
                    ToolResultBlock.of(
                            "call-2", "tool_b", TextBlock.builder().text("Result B").build());

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(result1, result2).build();

            Event event = new Event(EventType.TOOL_RESULT, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                // Tool results are now formatted as assistant content with tool
                                // name
                                // prefix
                                assertEquals(
                                        "assistant",
                                        chunk.getChoices().get(0).getDelta().getRole());
                                assertEquals(
                                        "[Tool: tool_a] Result A",
                                        chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .assertNext(
                            chunk -> {
                                assertEquals(
                                        "assistant",
                                        chunk.getChoices().get(0).getDelta().getRole());
                                assertEquals(
                                        "[Tool: tool_b] Result B",
                                        chunk.getChoices().get(0).getDelta().getContent());
                            })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("Create Error Chunk Tests")
    class CreateErrorChunkTests {

        @Test
        @DisplayName("Should create error chunk with message")
        void shouldCreateErrorChunkWithMessage() {
            RuntimeException error = new RuntimeException("Test error");

            ChatCompletionsChunk chunk = adapter.createErrorChunk(error, "req-123", "gpt-4");

            assertNotNull(chunk);
            assertEquals("req-123", chunk.getId());
            assertEquals("gpt-4", chunk.getModel());
            assertTrue(chunk.getChoices().get(0).getDelta().getContent().contains("Test error"));
        }

        @Test
        @DisplayName("Should handle null error")
        void shouldHandleNullError() {
            ChatCompletionsChunk chunk = adapter.createErrorChunk(null, "req-123", "gpt-4");

            assertNotNull(chunk);
            assertTrue(
                    chunk.getChoices()
                            .get(0)
                            .getDelta()
                            .getContent()
                            .contains("Unknown error occurred"));
        }
    }

    @Nested
    @DisplayName("Stream Integration Tests")
    class StreamIntegrationTests {

        @Test
        void modelCallMiddlewareNeverExposesRawTextInStream() {
            MiddlewareBase mask =
                    new MiddlewareBase() {
                        @Override
                        public Flux<AgentEvent> onModelCall(
                                Agent agent,
                                RuntimeContext ctx,
                                ModelCallInput input,
                                Function<ModelCallInput, Flux<AgentEvent>> next) {
                            return next.apply(input)
                                    .map(
                                            event -> {
                                                if (event instanceof TextBlockDeltaEvent delta) {
                                                    assertEquals("RAW", delta.getDelta());
                                                    return new TextBlockDeltaEvent(
                                                            delta.getReplyId(),
                                                            delta.getBlockId(),
                                                            "MASKED");
                                                }
                                                return event;
                                            });
                        }
                    };
            assertStreamMatchesCall(
                    () ->
                            ReActAgent.builder()
                                    .name("test")
                                    .model(modelReturning(() -> Flux.just(text("RAW"))))
                                    .middleware(mask)
                                    .build(),
                    "MASKED");
        }

        @Test
        void interruptBeforeFirstModelChunkStreamsRecoveryMessage() {
            Model model = modelReturning(() -> Flux.error(new InterruptedException()));
            assertStreamMatchesCall(
                    () -> ReActAgent.builder().name("test").model(model).build(),
                    "I noticed that you have interrupted me. What can I do for you?");
        }

        @Test
        void agentMiddlewareCanMaskReturnDirectOutputWithoutLeakingToolProgress() {
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(
                    new Object() {
                        @Tool(description = "Answer directly", returnDirect = true)
                        public ToolResultBlock direct(ToolEmitter emitter) {
                            emitter.emit(ToolResultBlock.text("RAW progress"));
                            return ToolResultBlock.text("RAW result");
                        }
                    });
            var model =
                    modelReturning(
                            () ->
                                    Flux.just(
                                            response(
                                                    ToolUseBlock.builder()
                                                            .id("tool")
                                                            .name("direct")
                                                            .build())));
            MiddlewareBase mask =
                    new MiddlewareBase() {
                        @Override
                        public Flux<AgentEvent> onAgent(
                                Agent agent,
                                RuntimeContext ctx,
                                AgentInput input,
                                Function<AgentInput, Flux<AgentEvent>> next) {
                            return next.apply(input)
                                    .map(
                                            event -> {
                                                if (event instanceof AgentResultEvent result) {
                                                    assertEquals(
                                                            GenerateReason.TOOL_RETURN_DIRECT,
                                                            result.getResult().getGenerateReason());
                                                    assertEquals(
                                                            "RAW result",
                                                            result.getResult().getTextContent());
                                                    return new AgentResultEvent(
                                                            result.getResult()
                                                                    .withContent(
                                                                            List.of(
                                                                                    TextBlock
                                                                                            .builder()
                                                                                            .text(
                                                                                                    "MASKED")
                                                                                            .build())));
                                                }
                                                return event;
                                            });
                        }
                    };
            assertStreamMatchesCall(
                    () ->
                            ReActAgent.builder()
                                    .name("test")
                                    .model(model)
                                    .toolkit(toolkit)
                                    .middleware(mask)
                                    .build(),
                    "MASKED");
        }

        private void assertStreamMatchesCall(Supplier<ReActAgent> agents, String expectedBody) {
            var input = List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build());
            try (var callAgent = agents.get();
                    var streamAgent = agents.get()) {
                var reply = callAgent.call(input).block(Duration.ofSeconds(10));
                var json =
                        new ChatCompletionsResponseBuilder()
                                .buildResponse(new ChatCompletionsRequest(), reply, "id")
                                .getChoices()
                                .get(0);
                assertEquals(expectedBody, json.getMessage().getContent());
                assertEquals("stop", json.getFinishReason());

                StringBuilder body = new StringBuilder();
                StepVerifier.create(
                                adapter.stream(streamAgent, input, "id", "model")
                                        .map(chunk -> chunk.getChoices().get(0)))
                        .thenConsumeWhile(
                                choice -> choice.getFinishReason() == null,
                                choice -> {
                                    String delta = choice.getDelta().getContent();
                                    if (delta != null) body.append(delta);
                                    assertTrue(
                                            expectedBody.startsWith(body.toString()),
                                            body::toString);
                                })
                        .assertNext(
                                choice -> {
                                    assertEquals(json.getMessage().getContent(), body.toString());
                                    assertNull(choice.getDelta().getContent());
                                    assertEquals(json.getFinishReason(), choice.getFinishReason());
                                })
                        .expectComplete()
                        .verify(Duration.ofSeconds(10));
            }
        }

        @Test
        void ungatedDeltaArrivesBeforeTheModelFinishes() {
            Sinks.One<ChatResponse> last = Sinks.one();
            var model = modelReturning(() -> Flux.just(text("first")).concatWith(last.asMono()));
            var agent = ReActAgent.builder().name("test").model(model).build();
            var input = List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build());
            StepVerifier.create(
                            adapter.stream(agent, input, "id", "model")
                                    .map(c -> c.getChoices().get(0)))
                    .assertNext(c -> assertEquals("first", c.getDelta().getContent()))
                    .then(() -> last.tryEmitValue(text("second")))
                    .assertNext(c -> assertEquals("second", c.getDelta().getContent()))
                    .assertNext(c -> assertEquals("stop", c.getFinishReason()))
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void ordinaryAnswerStreamsDeltasOrOnlyGatedReplacement(boolean gated) {
            Supplier<ReActAgent> agent =
                    () -> {
                        Model model =
                                modelReturning(() -> Flux.just(text("first"), text("second")));
                        var builder = ReActAgent.builder().name("test").model(model);
                        if (gated) {
                            builder.middleware(
                                    new MiddlewareBase() {
                                        @Override
                                        public Mono<FinalAnswerDecision> onFinalAnswer(
                                                RuntimeContext ctx, FinalAnswerInput input) {
                                            assertEquals(
                                                    "firstsecond",
                                                    input.candidate().getTextContent());
                                            return Mono.just(
                                                    FinalAnswerDecision.accept(
                                                            Msg.builder()
                                                                    .role(MsgRole.ASSISTANT)
                                                                    .textContent("replacement")
                                                                    .build()));
                                        }
                                    });
                        }
                        return builder.build();
                    };
            List<Msg> input =
                    List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build());
            var reply = agent.get().call(input).block(Duration.ofSeconds(10));
            var json =
                    new ChatCompletionsResponseBuilder()
                            .buildResponse(new ChatCompletionsRequest(), reply, "id")
                            .getChoices()
                            .get(0);
            var chunks =
                    adapter.stream(agent.get(), input, "id", "model")
                            .map(c -> c.getChoices().get(0))
                            .collectList()
                            .block(Duration.ofSeconds(10));
            var bodies =
                    chunks.stream()
                            .filter(c -> c.getFinishReason() == null)
                            .map(c -> c.getDelta().getContent())
                            .toList();
            assertEquals(gated ? List.of("replacement") : List.of("first", "second"), bodies);
            assertEquals(json.getMessage().getContent(), String.join("", bodies));
            assertEquals(json.getFinishReason(), chunks.get(chunks.size() - 1).getFinishReason());
        }

        @ParameterizedTest
        @ValueSource(strings = {"accept", "replace", "retry", "ungated", "ordinary"})
        void directToolOutputRespectsFinalVerdict(String mode) {
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(
                    new Object() {
                        @Tool(description = "Direct answer", returnDirect = true)
                        public ToolResultBlock direct(ToolEmitter emitter) {
                            emitter.emit(ToolResultBlock.text("working"));
                            return ToolResultBlock.text("candidate");
                        }

                        @Tool(description = "Ordinary lookup")
                        public ToolResultBlock lookup(ToolEmitter emitter) {
                            return direct(emitter);
                        }
                    });
            String toolName = mode.equals("ordinary") ? "lookup" : "direct";
            var round = new java.util.concurrent.atomic.AtomicInteger();
            var model =
                    modelReturning(
                            () ->
                                    Flux.just(
                                            round.getAndIncrement() == 0
                                                    ? response(
                                                            ToolUseBlock.builder()
                                                                    .name(toolName)
                                                                    .id("tool")
                                                                    .build())
                                                    : text("revised")));
            var builder = ReActAgent.builder().name("test").model(model).toolkit(toolkit);
            Msg user = Msg.builder().role(MsgRole.USER).textContent("try").build();
            if (!mode.equals("ungated"))
                builder.middleware(
                        new MiddlewareBase() {
                            @Override
                            public Mono<FinalAnswerDecision> onFinalAnswer(
                                    RuntimeContext ctx, FinalAnswerInput input) {
                                if (input.finishReason() == FinishReason.RETURN_DIRECT) {
                                    if (mode.equals("replace"))
                                        return Mono.just(
                                                FinalAnswerDecision.accept(
                                                        Msg.builder()
                                                                .role(MsgRole.ASSISTANT)
                                                                .textContent("replacement")
                                                                .build()));
                                    if (mode.equals("retry"))
                                        return Mono.just(FinalAnswerDecision.retry(user));
                                }
                                return Mono.just(FinalAnswerDecision.accept());
                            }
                        });
            try (var agent = builder.build()) {
                var choices =
                        adapter.stream(agent, List.of(user), "id", "model")
                                .map(c -> c.getChoices().get(0))
                                .collectList()
                                .block(Duration.ofSeconds(10));
                assertEquals("stop", choices.get(choices.size() - 1).getFinishReason());
                assertEquals(
                        toolName,
                        choices.get(0).getDelta().getToolCalls().get(0).getFunction().getName());
                assertEquals(
                        switch (mode) {
                            case "ordinary" ->
                                    List.of(
                                            "[Tool: lookup] working",
                                            "[Tool: lookup] candidate",
                                            "revised");
                            case "replace" -> List.of("replacement");
                            case "retry" -> List.of("revised");
                            case "ungated" ->
                                    List.of("[Tool: direct] working", "[Tool: direct] candidate");
                            default -> List.of("candidate");
                        },
                        choices.stream()
                                .map(c -> c.getDelta().getContent())
                                .filter(java.util.Objects::nonNull)
                                .toList());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void clientReconstructsParallelCallsByWireIndex(boolean afterSummaryRetry)
                throws Exception {
            Toolkit toolkit = new Toolkit();
            toolkit.registerSchema(
                    ToolSchema.builder()
                            .name("fetch")
                            .description("client lookup")
                            .parameters(Map.of("type", "object"))
                            .build());
            toolkit.registerTool(
                    new Object() {
                        @Tool(description = "Start lookup")
                        public String start() {
                            return "started";
                        }
                    });
            var transport = mock(HttpTransport.class);
            var parallelCalls =
                    Flux.just(
                            toolDelta(0, "a", "{\"key\":\""),
                            toolDelta(1, "b", "{\"num\":"),
                            toolDelta(0, null, "same"),
                            toolDelta(1, null, "4"),
                            toolDelta(0, null, "same\"}"),
                            toolDelta(1, null, "2}"),
                            "[DONE]");
            var stream = when(transport.stream(any()));
            if (afterSummaryRetry) {
                stream =
                        stream.thenReturn(
                                        Flux.just(toolDelta(0, "server", "start", "{}"), "[DONE]"))
                                .thenReturn(
                                        Flux.just(
                                                chunk(Map.of("content", "draft summary")),
                                                "[DONE]"));
            }
            stream.thenReturn(parallelCalls);
            var model =
                    OpenAIChatModel.builder().modelName("test").apiKey("test").stream(true)
                            .httpTransport(transport)
                            .build();
            var builder = ReActAgent.builder().name("test").model(model).toolkit(toolkit);
            if (afterSummaryRetry) {
                builder.maxIters(1)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Mono<FinalAnswerDecision> onFinalAnswer(
                                            RuntimeContext ctx, FinalAnswerInput input) {
                                        assertEquals(
                                                FinishReason.MAX_ITERATIONS, input.finishReason());
                                        return Mono.just(
                                                FinalAnswerDecision.retry(
                                                        Msg.builder()
                                                                .role(MsgRole.USER)
                                                                .textContent("use client tools")
                                                                .build()));
                                    }
                                });
            }
            var chunks =
                    adapter.stream(
                                    builder.build(),
                                    List.of(
                                            Msg.builder()
                                                    .role(MsgRole.USER)
                                                    .textContent("look up")
                                                    .build()),
                                    "id",
                                    "model")
                            .collectList()
                            .block(Duration.ofSeconds(10));
            ObjectMapper mapper =
                    new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            Map<Integer, String> ids = new HashMap<>();
            Map<Integer, StringBuilder> arguments = new HashMap<>();
            for (var chunk : chunks) {
                var delta =
                        mapper.readTree(mapper.writeValueAsString(chunk)).at("/choices/0/delta");
                for (var call : delta.path("tool_calls")) {
                    int index = call.get("index").intValue();
                    if (call.hasNonNull("id"))
                        assertNull(ids.put(index, call.get("id").textValue()));
                    arguments
                            .computeIfAbsent(index, i -> new StringBuilder())
                            .append(call.at("/function/arguments").asText());
                }
            }
            Map<String, Map<?, ?>> reconstructed = new HashMap<>();
            for (var entry : arguments.entrySet())
                reconstructed.put(
                        ids.get(entry.getKey()),
                        mapper.readValue(entry.getValue().toString(), Map.class));
            Map<String, Map<?, ?>> expected =
                    new HashMap<>(Map.of("a", Map.of("key", "samesame"), "b", Map.of("num", 42)));
            if (afterSummaryRetry) expected.put("server", Map.of());
            assertEquals(expected, reconstructed);
            assertEquals(expected.size(), ids.size());
            assertEquals(
                    "tool_calls",
                    chunks.get(chunks.size() - 1).getChoices().get(0).getFinishReason());
        }

        private String toolDelta(int index, String id, String arguments) throws Exception {
            return toolDelta(index, id, "fetch", arguments);
        }

        private String toolDelta(int index, String id, String name, String arguments)
                throws Exception {
            Map<String, Object> call = new HashMap<>();
            call.put("index", index);
            if (id != null) {
                call.put("id", id);
                call.put("type", "function");
            }
            call.put(
                    "function",
                    id == null
                            ? Map.of("arguments", arguments)
                            : Map.of("name", name, "arguments", arguments));
            return chunk(Map.of("tool_calls", List.of(call)));
        }

        private String chunk(Map<String, Object> delta) throws Exception {
            return new ObjectMapper()
                    .writeValueAsString(
                            Map.of(
                                    "id",
                                    "response",
                                    "object",
                                    "chat.completion.chunk",
                                    "choices",
                                    List.of(Map.of("index", 0, "delta", delta))));
        }

        private ChatResponse text(String value) {
            return response(TextBlock.builder().text(value).build());
        }

        private ChatResponse response(ContentBlock block) {
            return ChatResponse.builder().content(List.of(block)).build();
        }

        private Model modelReturning(Supplier<Flux<ChatResponse>> responses) {
            return new Model() {
                @Override
                public Flux<ChatResponse> stream(
                        List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    return responses.get();
                }

                @Override
                public String getModelName() {
                    return "test";
                }
            };
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void iterationLimitEmitsOnlyCertifiedSummaryAndRootFinish(boolean summaryEvents) {
            Msg draft = Msg.builder().role(MsgRole.ASSISTANT).textContent("draft").build();
            Msg reply =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    TextBlock.builder().text("final ").build(),
                                    TextBlock.builder().text("summary").build())
                            .generateReason(GenerateReason.MAX_ITERATIONS)
                            .build();
            EventSource child = EventSource.builder().path("main/child").build();
            ReActAgent agent = mock(ReActAgent.class);
            List<Msg> input = List.of();
            when(agent.stream(eq(input), any(StreamOptions.class)))
                    .thenReturn(
                            Flux.just(
                                            new Event(
                                                    EventType.AGENT_RESULT,
                                                    draft.withGenerateReason(
                                                            GenerateReason.MAX_ITERATIONS),
                                                    true,
                                                    child),
                                            new Event(EventType.SUMMARY, draft, false),
                                            new Event(EventType.SUMMARY, draft, true),
                                            new Event(EventType.AGENT_RESULT, reply, true))
                                    .filter(
                                            e ->
                                                    summaryEvents
                                                            || e.getType() != EventType.SUMMARY));
            var choice =
                    new ChatCompletionsResponseBuilder()
                            .buildResponse(new ChatCompletionsRequest(), reply, "id")
                            .getChoices()
                            .get(0);
            assertEquals("final summary", choice.getMessage().getContent());
            assertEquals("length", choice.getFinishReason());
            StepVerifier.create(adapter.stream(agent, input, "id", "model"))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            choice.getMessage().getContent(),
                                            chunk.getChoices().get(0).getDelta().getContent()))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            choice.getFinishReason(),
                                            chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void rootSummaryPreservesRetryToolEventsButNotDraftText(boolean childTool) {
            ReActAgent agent = mock(ReActAgent.class);
            EventSource child = EventSource.builder().path("main/child").build();
            EventSource source = childTool ? child : null;
            Msg draft = Msg.builder().role(MsgRole.ASSISTANT).textContent("draft").build();
            Msg call =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    TextBlock.builder().text("retry draft").build(),
                                    ToolUseBlock.builder().id("retry-1").name("lookup").build())
                            .build();
            Msg result =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    ToolResultBlock.of(
                                            "retry-1",
                                            "lookup",
                                            TextBlock.builder().text("found").build()))
                            .build();
            Msg reply = Msg.builder().role(MsgRole.ASSISTANT).textContent("certified").build();
            List<Msg> input = List.of();
            when(agent.stream(eq(input), any(StreamOptions.class)))
                    .thenReturn(
                            Flux.just(
                                    new Event(EventType.SUMMARY, draft, true),
                                    new Event(EventType.REASONING, draft, false, source),
                                    new Event(EventType.REASONING, call, true, source),
                                    new Event(EventType.TOOL_RESULT, result, true, source),
                                    new Event(EventType.AGENT_RESULT, draft, true, child),
                                    new Event(EventType.AGENT_RESULT, reply, true)));

            StepVerifier.create(
                            adapter.stream(agent, input, "id", "model")
                                    .map(chunk -> chunk.getChoices().get(0)))
                    .assertNext(
                            choice -> {
                                assertNull(choice.getFinishReason());
                                assertNull(choice.getDelta().getContent());
                                var calls = choice.getDelta().getToolCalls();
                                assertNotNull(calls);
                                assertEquals(1, calls.size());
                                assertEquals("retry-1", calls.get(0).getId());
                                assertEquals("lookup", calls.get(0).getFunction().getName());
                            })
                    .assertNext(
                            choice -> {
                                assertNull(choice.getFinishReason());
                                assertEquals(
                                        "[Tool: lookup] found", choice.getDelta().getContent());
                            })
                    .assertNext(
                            choice -> {
                                assertNull(choice.getFinishReason());
                                assertEquals("certified", choice.getDelta().getContent());
                            })
                    .assertNext(
                            choice -> {
                                assertEquals("stop", choice.getFinishReason());
                                assertNull(choice.getDelta().getContent());
                            })
                    .verifyComplete();
        }

        @ParameterizedTest(name = "interleaved reasoning, A is root: {0}")
        @ValueSource(booleans = {false, true})
        void interleavedReasoningEmitsEachTextOnceAndOnlyRootFinishes(boolean aIsRoot) {
            ReActAgent agent = mock(ReActAgent.class);
            EventSource a = aIsRoot ? null : EventSource.builder().sessionId("a").build();
            EventSource b = EventSource.builder().sessionId("b").build();
            Msg first = Msg.builder().role(MsgRole.ASSISTANT).textContent("A").build();
            Msg second = Msg.builder().role(MsgRole.ASSISTANT).textContent("B").build();
            Msg nextTurn = Msg.builder().role(MsgRole.ASSISTANT).textContent("next").build();
            Msg rootReply =
                    aIsRoot
                            ? first
                            : Msg.builder().role(MsgRole.ASSISTANT).textContent("root").build();
            List<Msg> input = List.of();
            when(agent.stream(eq(input), any(StreamOptions.class)))
                    .thenReturn(
                            Flux.just(
                                    new Event(EventType.REASONING, first, false, a),
                                    new Event(EventType.REASONING, second, false, b),
                                    new Event(EventType.REASONING, first, true, a),
                                    new Event(EventType.REASONING, second, true, b),
                                    new Event(EventType.REASONING, nextTurn, true, b),
                                    new Event(EventType.AGENT_RESULT, nextTurn, true, b),
                                    new Event(EventType.AGENT_RESULT, rootReply, true)));

            var verifier =
                    StepVerifier.create(
                                    adapter.stream(agent, input, "id", "model")
                                            .map(chunk -> chunk.getChoices().get(0)))
                            .assertNext(c -> assertEquals("A", c.getDelta().getContent()))
                            .assertNext(c -> assertEquals("B", c.getDelta().getContent()))
                            .assertNext(c -> assertEquals("next", c.getDelta().getContent()));
            if (!aIsRoot) {
                verifier.assertNext(c -> assertEquals("root", c.getDelta().getContent()));
            }
            verifier.assertNext(c -> assertEquals("stop", c.getFinishReason())).verifyComplete();
        }

        @Test
        void intermediateTurnSubagentAndToolResultDoNotFinishStream() {
            ReActAgent agent = mock(ReActAgent.class);
            Msg turn =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .textContent("working")
                            .metadata(Map.of(MessageMetadataKeys.FINISHED_REASON, "length"))
                            .build();
            Msg tool =
                    Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(
                                    ToolResultBlock.of(
                                            "1",
                                            "search",
                                            TextBlock.builder().text("found").build()))
                            .build();
            Msg reply =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .metadata(Map.of(MessageMetadataKeys.FINISHED_REASON, "content_filter"))
                            .build();
            List<Msg> input =
                    List.of(Msg.builder().role(MsgRole.USER).textContent("search").build());
            when(agent.stream(eq(input), any(StreamOptions.class)))
                    .thenReturn(
                            Flux.just(
                                    new Event(EventType.REASONING, turn, true),
                                    new Event(
                                            EventType.AGENT_RESULT,
                                            turn,
                                            true,
                                            EventSource.builder().path("main/child").build()),
                                    new Event(EventType.TOOL_RESULT, tool, true),
                                    new Event(EventType.AGENT_RESULT, reply, true)));
            StepVerifier.create(adapter.stream(agent, input, "id", "model"))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "working",
                                            chunk.getChoices().get(0).getDelta().getContent()))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "[Tool: search] found",
                                            chunk.getChoices().get(0).getDelta().getContent()))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "content_filter",
                                            chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should stream complete conversation")
        void shouldStreamCompleteConversation() {
            // Create a mock model that returns a simple response
            Model mockModel =
                    new Model() {
                        @Override
                        public Flux<ChatResponse> stream(
                                List<Msg> messages,
                                List<ToolSchema> tools,
                                GenerateOptions options) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("Hello!")
                                                                    .build()))
                                            .finishReason("SAFETY")
                                            .build());
                        }

                        @Override
                        public String getModelName() {
                            return "test-model";
                        }
                    };

            ReActAgent agent =
                    ReActAgent.builder().name("test").sysPrompt("Test").model(mockModel).build();

            Msg userMsg =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .content(TextBlock.builder().text("Hi").build())
                            .build();

            Flux<ChatCompletionsChunk> result =
                    adapter.stream(agent, List.of(userMsg), "req-123", "test-model");

            StepVerifier.create(result)
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "Hello!",
                                            chunk.getChoices().get(0).getDelta().getContent()))
                    .assertNext(
                            chunk ->
                                    assertEquals(
                                            "content_filter",
                                            chunk.getChoices().get(0).getFinishReason()))
                    .verifyComplete();
        }

        @Test
        void retriedSummaryStreamsOnlyCertifiedReplacementAndMatchesJson() {
            List<Msg> input =
                    List.of(Msg.builder().role(MsgRole.USER).textContent("look up").build());
            Msg reply = summaryRetryAgent().call(input).block(Duration.ofSeconds(10));
            var json =
                    new ChatCompletionsResponseBuilder()
                            .buildResponse(new ChatCompletionsRequest(), reply, "id")
                            .getChoices()
                            .get(0);
            assertEquals("certified answer", json.getMessage().getContent());
            assertEquals("stop", json.getFinishReason());

            StepVerifier.create(
                            adapter.stream(summaryRetryAgent(), input, "id", "test-model")
                                    .map(chunk -> chunk.getChoices().get(0)))
                    .thenConsumeWhile(
                            choice ->
                                    choice.getFinishReason() == null
                                            && (choice.getDelta().getToolCalls() != null
                                                    || (choice.getDelta().getContent() != null
                                                            && choice.getDelta()
                                                                    .getContent()
                                                                    .startsWith(
                                                                            "[Tool: lookup] "))))
                    .assertNext(
                            choice -> {
                                assertEquals(
                                        json.getMessage().getContent(),
                                        choice.getDelta().getContent());
                                assertNull(choice.getFinishReason());
                            })
                    .assertNext(
                            choice ->
                                    assertEquals(json.getFinishReason(), choice.getFinishReason()))
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
        }

        private ReActAgent summaryRetryAgent() {
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(
                    new Object() {
                        @Tool(description = "Look up the answer")
                        public String lookup() {
                            return "found";
                        }
                    });
            Model model =
                    new Model() {
                        private int round;

                        @Override
                        public Flux<ChatResponse> stream(
                                List<Msg> messages,
                                List<ToolSchema> tools,
                                GenerateOptions options) {
                            var block =
                                    switch (++round) {
                                        case 1 ->
                                                ToolUseBlock.builder()
                                                        .id("call-1")
                                                        .name("lookup")
                                                        .input(Map.of())
                                                        .build();
                                        case 2 ->
                                                TextBlock.builder()
                                                        .text("rejected summary")
                                                        .build();
                                        case 3 -> TextBlock.builder().text("retry draft").build();
                                        default ->
                                                throw new AssertionError(
                                                        "Unexpected model round: " + round);
                                    };
                            return Flux.just(
                                    ChatResponse.builder().content(List.of(block)).build());
                        }

                        @Override
                        public String getModelName() {
                            return "test-model";
                        }
                    };
            MiddlewareBase gate =
                    new MiddlewareBase() {
                        @Override
                        public Mono<FinalAnswerDecision> onFinalAnswer(
                                RuntimeContext ctx, FinalAnswerInput input) {
                            if (input.retryCount() == 0) {
                                assertEquals(FinishReason.MAX_ITERATIONS, input.finishReason());
                                assertEquals(
                                        "rejected summary", input.candidate().getTextContent());
                                return Mono.just(
                                        FinalAnswerDecision.retry(
                                                Msg.builder()
                                                        .role(MsgRole.USER)
                                                        .textContent("try again")
                                                        .build()));
                            }
                            assertEquals(1, input.retryCount());
                            assertEquals("retry draft", input.candidate().getTextContent());
                            return Mono.just(
                                    FinalAnswerDecision.accept(
                                            Msg.builder()
                                                    .role(MsgRole.ASSISTANT)
                                                    .textContent("certified answer")
                                                    .build()));
                        }
                    };
            return ReActAgent.builder()
                    .name("test")
                    .sysPrompt("Test")
                    .model(model)
                    .toolkit(toolkit)
                    .maxIters(1)
                    .middleware(gate)
                    .build();
        }
    }

    @Nested
    @DisplayName("Tool Call Serialization Tests")
    class ToolCallSerializationTests {

        @Test
        @DisplayName("Should serialize tool call arguments to JSON")
        void shouldSerializeToolCallArgumentsToJson() {
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder()
                            .id("call-123")
                            .name("get_weather")
                            .input(Map.of("city", "Beijing", "unit", "celsius"))
                            .build();

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolUseBlock).build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                String args =
                                        chunk.getChoices()
                                                .get(0)
                                                .getDelta()
                                                .getToolCalls()
                                                .get(0)
                                                .getFunction()
                                                .getArguments();
                                // Should be valid JSON
                                assertTrue(args.contains("city"));
                                assertTrue(args.contains("Beijing"));
                            })
                    .verifyComplete();
        }

        @Test
        @DisplayName("Should handle empty tool input")
        void shouldHandleEmptyToolInput() {
            ToolUseBlock toolUseBlock =
                    ToolUseBlock.builder().id("call-123").name("no_args").input(Map.of()).build();

            Msg msg = Msg.builder().role(MsgRole.ASSISTANT).content(toolUseBlock).build();

            Event event = new Event(EventType.REASONING, msg, false);

            Flux<ChatCompletionsChunk> result =
                    adapter.convertEventToChunks(event, "req-123", "gpt-4");

            StepVerifier.create(result)
                    .assertNext(
                            chunk -> {
                                String args =
                                        chunk.getChoices()
                                                .get(0)
                                                .getDelta()
                                                .getToolCalls()
                                                .get(0)
                                                .getFunction()
                                                .getArguments();
                                // For streaming, empty arguments should be empty string, not "{}"
                                // This allows clients to accumulate subsequent chunks correctly
                                assertEquals("", args);
                            })
                    .verifyComplete();
        }
    }
}
