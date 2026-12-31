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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** End-to-end tests for the ReAct reply loop. */
class ReActAgentNewLoopReplyTest {

    private static AgentState newState() {
        return AgentState.builder().sessionId("session-1").build();
    }

    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger(0);

        ScriptedModel(List<Supplier<Flux<ChatResponse>>> scripts) {
            this.scripts = scripts;
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = idx.getAndIncrement();
            if (i >= scripts.size()) {
                return Flux.just(textResponse(""));
            }
            return scripts.get(i).get();
        }
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.<ContentBlock>of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static ChatResponse toolUseResponse(String toolId, String toolName, String inputJson) {
        Map<String, Object> input = new HashMap<>();
        input.put("query", inputJson);
        return ChatResponse.builder()
                .content(
                        List.<ContentBlock>of(
                                ToolUseBlock.builder()
                                        .id(toolId)
                                        .name(toolName)
                                        .input(input)
                                        .build()))
                .build();
    }

    private static Toolkit toolkitWith(AgentTool tool) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);
        return toolkit;
    }

    private static Toolkit toolkitWithExternalSchema() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("external_api")
                        .description("Execute API outside the agent runtime")
                        .parameters(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("query", Map.of("type", "string"))))
                        .build());
        return toolkit;
    }

    private static final class EchoTool implements AgentTool {
        @Override
        public String getName() {
            return "echo";
        }

        @Override
        public String getDescription() {
            return "echoes the input";
        }

        @Override
        public Map<String, Object> getParameters() {
            Map<String, Object> schema = new HashMap<>();
            schema.put("type", "object");
            Map<String, Object> props = new HashMap<>();
            Map<String, Object> q = new HashMap<>();
            q.put("type", "string");
            props.put("query", q);
            schema.put("properties", props);
            return schema;
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text("echo:" + q));
        }
    }

    @Test
    void textOnlyReplyEmitsExpectedEventOrder() {
        ChatModelBase model =
                new ScriptedModel(List.of(() -> Flux.just(textResponse("hello world"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(new Toolkit())
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        assertTrue(events.get(0) instanceof AgentStartEvent);
        assertTrue(events.get(events.size() - 1) instanceof AgentEndEvent);
        long modelStarts = events.stream().filter(e -> e instanceof ModelCallStartEvent).count();
        long modelEnds = events.stream().filter(e -> e instanceof ModelCallEndEvent).count();
        assertEquals(1L, modelStarts);
        assertEquals(1L, modelEnds);
    }

    @Test
    void callResolvesToFinalAssistantMsg() {
        ChatModelBase model = new ScriptedModel(List.of(() -> Flux.just(textResponse("answer"))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        Msg userMsg = Msg.builder().role(MsgRole.USER).textContent("hi").build();
        Msg result = agent.call(List.of(userMsg)).block();

        assertNotNull(result);
        assertEquals(MsgRole.ASSISTANT, result.getRole());
        List<TextBlock> texts = result.getContentBlocks(TextBlock.class);
        assertEquals(1, texts.size());
        assertEquals("answer", texts.get(0).getText());
        assertTrue(
                agent.getAgentState().getContext().size() >= 2,
                "user + assistant expected in state");
    }

    @Test
    void toolCallIterationThenTextTerminates() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "echo", "ping")),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int iReplyStart = indexOf(events, AgentStartEvent.class);
        int iToolCallStart = indexOf(events, ToolCallStartEvent.class);
        int iToolCallEnd = indexOf(events, ToolCallEndEvent.class);
        int iModelCallEnd1 = indexOf(events, ModelCallEndEvent.class);
        int iToolResultStart = indexOf(events, ToolResultStartEvent.class);
        int iToolResultEnd = indexOf(events, ToolResultEndEvent.class);
        int iReplyEnd = indexOf(events, AgentEndEvent.class);

        assertTrue(iReplyStart >= 0);
        assertTrue(iToolCallStart > iReplyStart);
        assertTrue(iToolCallEnd > iToolCallStart);
        assertTrue(iModelCallEnd1 > iToolCallEnd);
        assertTrue(iToolResultStart > iModelCallEnd1);
        assertTrue(iToolResultEnd > iToolResultStart);
        assertTrue(iReplyEnd > iToolResultEnd);

        int firstModelStart = indexOf(events, ModelCallStartEvent.class);
        int secondModelStart = indexOfFrom(events, ModelCallStartEvent.class, firstModelStart + 1);
        assertTrue(secondModelStart > iToolResultEnd, "second iteration should follow tool result");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void streamedToolCallKeepsOneIdThroughExecution(boolean providerIdPresent) {
        String providerId = providerIdPresent ? "provided-call-id" : null;
        ChatResponse start =
                ChatResponse.builder()
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id(providerId)
                                                .name("echo")
                                                .content("{\"query\":")
                                                .build()))
                        .build();
        ChatResponse continuation =
                ChatResponse.builder()
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .name("__fragment__")
                                                .content("\"ping\"}")
                                                .build()))
                        .build();
        ChatResponse end = ChatResponse.builder().content(List.of()).build();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.concat(
                                                Mono.just(start),
                                                Mono.delay(Duration.ofMillis(40))
                                                        .thenReturn(continuation),
                                                Mono.delay(Duration.ofMillis(40)).thenReturn(end)),
                                () -> Flux.just(textResponse("done"))));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build()) {
            List<AgentEvent> events =
                    agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);
            String id =
                    events.stream()
                            .filter(ToolCallStartEvent.class::isInstance)
                            .map(ToolCallStartEvent.class::cast)
                            .findFirst()
                            .orElseThrow()
                            .getToolCallId();
            assertNotNull(id);
            if (providerIdPresent) {
                assertEquals(providerId, id);
            }
            assertEquals(
                    List.of(id, id),
                    events.stream()
                            .filter(ToolCallDeltaEvent.class::isInstance)
                            .map(ToolCallDeltaEvent.class::cast)
                            .map(ToolCallDeltaEvent::getToolCallId)
                            .toList());
            assertEquals(
                    List.of(id),
                    events.stream()
                            .filter(ToolCallEndEvent.class::isInstance)
                            .map(ToolCallEndEvent.class::cast)
                            .map(ToolCallEndEvent::getToolCallId)
                            .toList());
            assertEquals(
                    List.of(id),
                    events.stream()
                            .filter(ToolResultEndEvent.class::isInstance)
                            .map(ToolResultEndEvent.class::cast)
                            .map(ToolResultEndEvent::getToolCallId)
                            .toList());
            List<Msg> history = agent.getAgentState().getContext();
            List<ToolUseBlock> calls =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            List<ToolResultBlock> results =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of(id), calls.stream().map(ToolUseBlock::getId).toList());
            assertEquals(List.of(id), results.stream().map(ToolResultBlock::getId).toList());
            assertEquals("echo:ping", ((TextBlock) results.get(0).getOutput().get(0)).getText());
        }
    }

    @Test
    void externalToolCallReturnsSuspendedMessage() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                toolUseResponse(
                                                        "ext1", "external_api", "/users"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWithExternalSchema())
                        .build();

        Msg result = agent.call(List.of()).block();

        assertNotNull(result);
        assertEquals(GenerateReason.TOOL_SUSPENDED, result.getGenerateReason());
        assertEquals(1, result.getContentBlocks(ToolUseBlock.class).size());

        List<ToolResultBlock> toolResults = result.getContentBlocks(ToolResultBlock.class);
        assertEquals(1, toolResults.size());
        ToolResultBlock toolResult = toolResults.get(0);
        assertEquals("ext1", toolResult.getId());
        assertEquals("external_api", toolResult.getName());
        assertTrue(toolResult.isSuspended());
        assertEquals(ToolResultState.SUSPENDED, toolResult.getState());
        assertTrue(
                toolResult.getOutput().isEmpty(),
                "suspended marker must not fabricate tool output");
    }

    @Test
    void externalToolCallEmitsRequireExternalExecutionEvent() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                toolUseResponse(
                                                        "ext1", "external_api", "/users"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWithExternalSchema())
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int iRequireExternal = indexOf(events, RequireExternalExecutionEvent.class);

        assertEquals(
                -1,
                indexOf(events, ToolResultEndEvent.class),
                "a suspended tool must not emit a result end event");
        assertEquals(
                -1,
                indexOf(events, ToolResultTextDeltaEvent.class),
                "a suspended tool must not emit result content");
        assertTrue(iRequireExternal >= 0, "RequireExternalExecutionEvent expected");

        RequireExternalExecutionEvent event =
                (RequireExternalExecutionEvent) events.get(iRequireExternal);
        assertEquals(1, event.getToolCalls().size());
        assertEquals("ext1", event.getToolCalls().get(0).getId());
        assertEquals("external_api", event.getToolCalls().get(0).getName());
    }

    @Test
    void externalToolResultResumeEmitsExternalExecutionResultEvent() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("ext1", "external_api", "/users")),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWithExternalSchema())
                        .build();

        List<AgentEvent> firstEvents = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(firstEvents);
        int iRequireExternal = indexOf(firstEvents, RequireExternalExecutionEvent.class);
        assertTrue(iRequireExternal >= 0, "RequireExternalExecutionEvent expected");

        RequireExternalExecutionEvent requireEvent =
                (RequireExternalExecutionEvent) firstEvents.get(iRequireExternal);
        ToolResultBlock externalResult =
                ToolResultBlock.builder()
                        .id("ext1")
                        .name("external_api")
                        .output(TextBlock.builder().text("external result").build())
                        .state(ToolResultState.SUCCESS)
                        .build();
        Msg resumeMsg = Msg.builder().role(MsgRole.TOOL).content(externalResult).build();

        List<AgentEvent> resumedEvents =
                agent.streamEvents(List.of(resumeMsg)).collectList().block();
        assertNotNull(resumedEvents);

        int iExternalResult = indexOf(resumedEvents, ExternalExecutionResultEvent.class);
        int iModelStart = indexOf(resumedEvents, ModelCallStartEvent.class);
        assertTrue(iExternalResult >= 0, "ExternalExecutionResultEvent expected");
        assertTrue(
                iModelStart > iExternalResult,
                "ExternalExecutionResultEvent should be emitted before resumed reasoning");

        ExternalExecutionResultEvent resultEvent =
                (ExternalExecutionResultEvent) resumedEvents.get(iExternalResult);
        assertEquals(requireEvent.getReplyId(), resultEvent.getReplyId());
        assertEquals(1, resultEvent.getToolResults().size());
        assertEquals("ext1", resultEvent.getToolResults().get(0).getId());

        AgentResultEvent agentResult =
                (AgentResultEvent)
                        resumedEvents.get(indexOf(resumedEvents, AgentResultEvent.class));
        assertEquals("done", agentResult.getResult().getTextContent());
    }

    @Test
    void maxItersOverflowEmitsExceedMaxItersEvent() {
        Supplier<Flux<ChatResponse>> loop = () -> Flux.just(toolUseResponse("tc", "echo", "x"));
        ChatModelBase model = new ScriptedModel(List.of(loop, loop, loop, loop, loop));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .maxIters(2)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int iExceed = indexOf(events, ExceedMaxItersEvent.class);
        assertTrue(iExceed >= 0, "ExceedMaxItersEvent expected when maxIters is reached");
        ExceedMaxItersEvent overflow = (ExceedMaxItersEvent) events.get(iExceed);
        assertEquals(2, overflow.getMaxIters());
    }

    @Test
    void textStartClosesThinkingBeforeTextBegins() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("think")
                                                                .build(),
                                                        TextBlock.builder()
                                                                .text("text")
                                                                .build()))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int thinkingStart = indexOf(events, ThinkingBlockStartEvent.class);
        int thinkingEnd = indexOf(events, ThinkingBlockEndEvent.class);
        int textStart = indexOf(events, TextBlockStartEvent.class);
        assertTrue(thinkingStart >= 0);
        assertTrue(thinkingEnd > thinkingStart);
        assertTrue(textStart > thinkingEnd);
    }

    @Test
    void toolCallStartClosesTextThinkingAndPreviousTools() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("think")
                                                                .build(),
                                                        TextBlock.builder().text("text").build(),
                                                        ToolUseBlock.builder()
                                                                .id("tc1")
                                                                .name("calc")
                                                                .input(Map.of("query", "1"))
                                                                .build(),
                                                        ToolUseBlock.builder()
                                                                .id("tc2")
                                                                .name("search")
                                                                .input(Map.of("query", "2"))
                                                                .build()))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int thinkingEnd = indexOf(events, ThinkingBlockEndEvent.class);
        int textStart = indexOf(events, TextBlockStartEvent.class);
        int textEnd = indexOf(events, TextBlockEndEvent.class);
        int tool1Start = indexOf(events, ToolCallStartEvent.class);
        int tool1End = indexOf(events, ToolCallEndEvent.class);
        int tool2Start = indexOfFrom(events, ToolCallStartEvent.class, tool1Start + 1);

        assertTrue(thinkingEnd >= 0);
        assertTrue(textStart > thinkingEnd);
        assertTrue(textEnd > textStart);
        assertTrue(tool1Start > thinkingEnd);
        assertTrue(tool1Start > textEnd);
        assertTrue(tool1End > tool1Start);
        assertTrue(tool2Start > tool1End);
    }

    @Test
    void modelEndFlushesRemainingTextAndThinking() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("think")
                                                                .build(),
                                                        TextBlock.builder()
                                                                .text("text")
                                                                .build()))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int modelEnd = indexOf(events, ModelCallEndEvent.class);
        int textEnd = indexOf(events, TextBlockEndEvent.class);
        int thinkingEnd = indexOf(events, ThinkingBlockEndEvent.class);
        assertTrue(textEnd > 0 && textEnd < modelEnd);
        assertTrue(thinkingEnd > 0 && thinkingEnd < modelEnd);
    }

    @Test
    void consecutiveTextChunksEmitSingleStartAndEnd() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        TextBlock.builder().text("hello").build()),
                                                chatResponse(
                                                        TextBlock.builder()
                                                                .text(" world")
                                                                .build()))));
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(new Toolkit()).build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        assertEquals(1L, countOf(events, TextBlockStartEvent.class));
        assertEquals(1L, countOf(events, TextBlockEndEvent.class));
        assertTrue(
                indexOf(events, TextBlockEndEvent.class)
                        < indexOf(events, ModelCallEndEvent.class));
    }

    @Test
    void textSeparatedByToolCallUsesDistinctBlockIds() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        TextBlock.builder().text("before").build()),
                                                chatResponse(
                                                        ToolUseBlock.builder()
                                                                .id("tc1")
                                                                .name("echo")
                                                                .input(Map.of("query", "ping"))
                                                                .build()),
                                                chatResponse(
                                                        TextBlock.builder().text("after").build())),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int firstModelEnd = indexOf(events, ModelCallEndEvent.class);
        List<TextBlockStartEvent> starts =
                events.subList(0, firstModelEnd).stream()
                        .filter(TextBlockStartEvent.class::isInstance)
                        .map(TextBlockStartEvent.class::cast)
                        .toList();
        List<TextBlockEndEvent> ends =
                events.subList(0, firstModelEnd).stream()
                        .filter(TextBlockEndEvent.class::isInstance)
                        .map(TextBlockEndEvent.class::cast)
                        .toList();
        List<TextBlockDeltaEvent> deltas =
                events.subList(0, firstModelEnd).stream()
                        .filter(TextBlockDeltaEvent.class::isInstance)
                        .map(TextBlockDeltaEvent.class::cast)
                        .toList();

        assertEquals(
                List.of("text", "text-2"),
                starts.stream().map(TextBlockStartEvent::getBlockId).toList());
        assertEquals(
                List.of("text", "text-2"),
                deltas.stream().map(TextBlockDeltaEvent::getBlockId).toList());
        assertEquals(
                List.of("text", "text-2"),
                ends.stream().map(TextBlockEndEvent::getBlockId).toList());
    }

    @Test
    void thinkingSeparatedByToolCallUsesDistinctBlockIds() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("before")
                                                                .build()),
                                                chatResponse(
                                                        ToolUseBlock.builder()
                                                                .id("tc1")
                                                                .name("echo")
                                                                .input(Map.of("query", "ping"))
                                                                .build()),
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("after")
                                                                .build())),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int firstModelEnd = indexOf(events, ModelCallEndEvent.class);
        List<ThinkingBlockStartEvent> starts =
                events.subList(0, firstModelEnd).stream()
                        .filter(ThinkingBlockStartEvent.class::isInstance)
                        .map(ThinkingBlockStartEvent.class::cast)
                        .toList();
        List<ThinkingBlockEndEvent> ends =
                events.subList(0, firstModelEnd).stream()
                        .filter(ThinkingBlockEndEvent.class::isInstance)
                        .map(ThinkingBlockEndEvent.class::cast)
                        .toList();
        List<ThinkingBlockDeltaEvent> deltas =
                events.subList(0, firstModelEnd).stream()
                        .filter(ThinkingBlockDeltaEvent.class::isInstance)
                        .map(ThinkingBlockDeltaEvent.class::cast)
                        .toList();

        assertEquals(
                List.of("thinking", "thinking-2"),
                starts.stream().map(ThinkingBlockStartEvent::getBlockId).toList());
        assertEquals(
                List.of("thinking", "thinking-2"),
                deltas.stream().map(ThinkingBlockDeltaEvent::getBlockId).toList());
        assertEquals(
                List.of("thinking", "thinking-2"),
                ends.stream().map(ThinkingBlockEndEvent::getBlockId).toList());
    }

    @Test
    void summaryModelCallClosesThinkingBeforeTextAndFlushesTextBeforeModelEnd() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc", "echo", "x")),
                                () ->
                                        Flux.just(
                                                chatResponse(
                                                        ThinkingBlock.builder()
                                                                .thinking("summarizing")
                                                                .build(),
                                                        TextBlock.builder()
                                                                .text("summary")
                                                                .build()))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .maxIters(1)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int exceed = indexOf(events, ExceedMaxItersEvent.class);
        int summaryModelStart = indexOfFrom(events, ModelCallStartEvent.class, exceed + 1);
        int summaryThinkingEnd =
                indexOfFrom(events, ThinkingBlockEndEvent.class, summaryModelStart);
        int summaryTextStart = indexOfFrom(events, TextBlockStartEvent.class, summaryModelStart);
        int summaryTextEnd = indexOfFrom(events, TextBlockEndEvent.class, summaryTextStart);
        int summaryModelEnd = indexOfFrom(events, ModelCallEndEvent.class, summaryModelStart);

        assertTrue(exceed >= 0);
        assertTrue(summaryModelStart > exceed);
        assertTrue(summaryThinkingEnd > summaryModelStart);
        assertTrue(summaryTextStart > summaryThinkingEnd);
        assertTrue(summaryTextEnd > summaryTextStart);
        assertTrue(summaryModelEnd > summaryTextEnd);
    }

    @Test
    void summaryFailurePreservesMaxIterationsAndMarksFailure() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc", "echo", "x")),
                                () -> Flux.error(new RuntimeException("summary failed"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .maxIters(1)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();

        assertNotNull(events);
        AgentResultEvent resultEvent =
                (AgentResultEvent) events.get(indexOf(events, AgentResultEvent.class));
        Msg result = resultEvent.getResult();
        assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
        assertEquals(Boolean.TRUE, result.getMetadata().get(MessageMetadataKeys.SUMMARY_FAILED));
        assertTrue(result.getTextContent().contains("Error generating summary"));
    }

    @Test
    void summaryModelCallExposesEmptyToolsToMiddleware() {
        AtomicInteger modelCallCount = new AtomicInteger();
        AtomicReference<List<ToolSchema>> summaryTools = new AtomicReference<>();
        MiddlewareBase middleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_MODEL_CALL);
                    }

                    @Override
                    public Flux<AgentEvent> onModelCall(
                            Agent agent,
                            RuntimeContext ctx,
                            ModelCallInput input,
                            Function<ModelCallInput, Flux<AgentEvent>> next) {
                        if (modelCallCount.incrementAndGet() == 2) {
                            summaryTools.set(List.copyOf(input.tools()));
                        }
                        return next.apply(input);
                    }
                };
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc", "echo", "x")),
                                () -> Flux.just(textResponse("summary"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .middlewares(List.of(middleware))
                        .maxIters(1)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();

        assertNotNull(events);
        assertEquals(List.of(), summaryTools.get());
        AgentResultEvent resultEvent =
                (AgentResultEvent) events.get(indexOf(events, AgentResultEvent.class));
        assertEquals("summary", resultEvent.getResult().getTextContent());
    }

    @Test
    void thinkingAndTextTransitionsCloseActiveBlocksWithoutNesting() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                textResponse("before"),
                                                thinkingResponse("mid"),
                                                textResponse("after"),
                                                toolUseResponse("tc1", "echo", "ping"),
                                                thinkingResponse("post-tool-think"),
                                                toolUseResponse("tc2", "echo", "pong"),
                                                textResponse("post-tool-text")),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int firstModelEnd = indexOf(events, ModelCallEndEvent.class);
        assertEquals(
                List.of(
                        "text-start:text",
                        "text-delta:text:before",
                        "text-end:text",
                        "think-start:thinking",
                        "think-delta:thinking:mid",
                        "think-end:thinking",
                        "text-start:text-2",
                        "text-delta:text-2:after",
                        "text-end:text-2",
                        "tool-start:tc1:echo",
                        "tool-end:tc1",
                        "think-start:thinking-2",
                        "think-delta:thinking-2:post-tool-think",
                        "think-end:thinking-2",
                        "tool-start:tc2:echo",
                        "tool-end:tc2",
                        "text-start:text-3",
                        "text-delta:text-3:post-tool-text",
                        "text-end:text-3"),
                blockLifecycleTrace(events.subList(0, firstModelEnd)));
    }

    @Test
    void toolCallLifecycleKeepsSingleStartEndAcrossDelayedNamesDataChunksAndInterleaving() {
        DataBlock audioChunk =
                DataBlock.builder().source(new Base64Source("audio/wav", "UklGRg==")).build();
        ThinkingBlock metadataOnlyThinking =
                ThinkingBlock.builder()
                        .thinking("")
                        .metadata(Map.of("encrypted_content", "sig"))
                        .build();
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                textResponse("intro"),
                                                chatResponse(
                                                        metadataOnlyThinking,
                                                        TextBlock.builder().text("").build()),
                                                textResponse("!"),
                                                chatResponse(
                                                        toolChunk("tc1", "   ", "{\"query\":")),
                                                chatResponse(toolChunk("tc1", "echo", "\"pi")),
                                                chatResponse(audioChunk, metadataOnlyThinking),
                                                chatResponse(
                                                        toolChunk("tc1", "__fragment__", "ng\"}")),
                                                chatResponse(
                                                        toolChunk(
                                                                "tc2",
                                                                "echo",
                                                                "{\"query\":\"pong\"}")),
                                                chatResponse(
                                                        toolChunk("tc1", "echo", ""),
                                                        toolChunk("tc2", "echo", ""))),
                                () -> Flux.just(textResponse("done"))));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(new EchoTool()))
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of()).collectList().block();
        assertNotNull(events);

        int firstModelEnd = indexOf(events, ModelCallEndEvent.class);
        assertEquals(
                List.of(
                        "text-start:text",
                        "text-delta:text:intro",
                        "text-delta:text:!",
                        "text-end:text",
                        "tool-start:tc1:echo",
                        "tool-delta:tc1:echo:{\"query\":",
                        "tool-delta:tc1:echo:\"pi",
                        "tool-delta:tc1:echo:ng\"}",
                        "tool-end:tc1",
                        "tool-start:tc2:echo",
                        "tool-delta:tc2:echo:{\"query\":\"pong\"}",
                        "tool-end:tc2"),
                blockLifecycleTrace(events.subList(0, firstModelEnd)));
    }

    private static ChatResponse thinkingResponse(String thinking) {
        return chatResponse(ThinkingBlock.builder().thinking(thinking).build());
    }

    private static ToolUseBlock toolChunk(String id, String name, String content) {
        return ToolUseBlock.builder().id(id).name(name).content(content).build();
    }

    private static List<String> blockLifecycleTrace(List<AgentEvent> events) {
        List<String> trace = new ArrayList<>();
        for (AgentEvent event : events) {
            if (event instanceof TextBlockStartEvent e) {
                trace.add("text-start:" + e.getBlockId());
            } else if (event instanceof TextBlockDeltaEvent e) {
                trace.add("text-delta:" + e.getBlockId() + ":" + e.getDelta());
            } else if (event instanceof TextBlockEndEvent e) {
                trace.add("text-end:" + e.getBlockId());
            } else if (event instanceof ThinkingBlockStartEvent e) {
                trace.add("think-start:" + e.getBlockId());
            } else if (event instanceof ThinkingBlockDeltaEvent e) {
                trace.add("think-delta:" + e.getBlockId() + ":" + e.getDelta());
            } else if (event instanceof ThinkingBlockEndEvent e) {
                trace.add("think-end:" + e.getBlockId());
            } else if (event instanceof ToolCallStartEvent e) {
                trace.add("tool-start:" + e.getToolCallId() + ":" + e.getToolCallName());
            } else if (event instanceof ToolCallDeltaEvent e) {
                trace.add(
                        "tool-delta:"
                                + e.getToolCallId()
                                + ":"
                                + e.getToolCallName()
                                + ":"
                                + e.getDelta());
            } else if (event instanceof ToolCallEndEvent e) {
                trace.add("tool-end:" + e.getToolCallId());
            }
        }
        return trace;
    }

    private static int indexOf(List<AgentEvent> events, Class<?> type) {
        return indexOfFrom(events, type, 0);
    }

    private static int indexOfFrom(List<AgentEvent> events, Class<?> type, int start) {
        for (int i = start; i < events.size(); i++) {
            if (type.isInstance(events.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static long countOf(List<AgentEvent> events, Class<?> type) {
        return events.stream().filter(type::isInstance).count();
    }

    private static ChatResponse chatResponse(ContentBlock... blocks) {
        return ChatResponse.builder().content(List.of(blocks)).build();
    }
}
