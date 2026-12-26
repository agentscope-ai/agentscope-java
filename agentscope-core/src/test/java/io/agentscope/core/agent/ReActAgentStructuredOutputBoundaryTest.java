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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AllToolsDeniedEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.observation.ActionObservation;
import io.agentscope.core.observation.ActionObservationException;
import io.agentscope.core.observation.ActionObserver;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ReActAgentStructuredOutputBoundaryTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String APPROVED_ANSWER = "Approved result";
    private static final String SESSION_ID = "boundary-test";
    private static final List<Msg> INPUT =
            List.of(new UserMessage("Run sensitive lookup and summarize."));
    private static final JsonNode SCHEMA =
            JsonUtils.getJsonCodec()
                    .fromJson(
                            """
                            {"type":"object","properties":{"answer":{"type":"string"}},
                             "required":["answer"],"additionalProperties":false}
                            """,
                            JsonNode.class);

    public record Answer(String answer) {}

    enum Invocation {
        CALL_CLASS,
        CALL_SCHEMA,
        STREAM_CLASS,
        STREAM_SCHEMA
    }

    enum Continuation {
        SAME_AGENT,
        JOURNAL_RESTORED,
        SNAPSHOT_RESTORED
    }

    static Stream<Arguments> permissionResumeModes() {
        List<Arguments> modes = new ArrayList<>();
        for (Invocation invocation : Invocation.values()) {
            for (Continuation continuation : Continuation.values()) {
                modes.add(Arguments.of(invocation, continuation));
            }
        }
        return modes.stream();
    }

    @ParameterizedTest(name = "{0}, continuation={1}")
    @MethodSource("permissionResumeModes")
    void permissionAskingPreservesPendingToolAndResumesWithoutFallback(
            Invocation invocation, Continuation continuation) {
        AtomicInteger toolExecutions = new AtomicInteger();
        AskingTool askingTool = new AskingTool("sensitiveLookup", toolExecutions);
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(askingTool);

        ScriptedNativeModel model = new ScriptedNativeModel();
        ReActAgent.Builder builder =
                ReActAgent.builder().name("boundary-agent").model(model).toolkit(toolkit);
        if (continuation == Continuation.SNAPSHOT_RESTORED) {
            builder.stateStore(new InMemoryAgentStateStore());
        } else {
            builder.threadJournalStore(new InMemoryThreadJournalStore());
        }

        Run paused;
        try (ReActAgent agent = builder.build()) {
            paused = invoke(agent, INPUT, invocation);
            assertEquals(GenerateReason.PERMISSION_ASKING, paused.result().getGenerateReason());
            assertFalse(paused.result().hasStructuredData());
            assertEquals(1, model.requests.get(), "Permission pause must not trigger fallback");
            assertEquals(0, toolExecutions.get(), "Paused tool must not execute yet");
            assertFalse(model.sawGenerateResponseTool, "Must not inject fallback tool");

            List<ToolUseBlock> askingBlocks = paused.result().getContentBlocks(ToolUseBlock.class);
            assertEquals(1, askingBlocks.size());
            assertEquals(ToolCallState.ASKING, askingBlocks.get(0).getState());
            assertEquals("ask-1", askingBlocks.get(0).getId());
            if (isStreaming(invocation)) {
                assertEquals(1, eventsOf(paused.events(), RequireUserConfirmEvent.class).size());
                assertEquals(1, eventsOf(paused.events(), RequestStopEvent.class).size());
            }

            if (continuation == Continuation.SAME_AGENT) {
                assertConfirmedResume(agent, model, toolExecutions, paused, invocation);
                return;
            }
        }

        try (ReActAgent restored = builder.build()) {
            assertConfirmedResume(restored, model, toolExecutions, paused, invocation);
        }
    }

    @ParameterizedTest
    @EnumSource(Invocation.class)
    void permissionAskingResumeFallbackAfterInvalidPostToolJsonDoesNotReExecuteTool(
            Invocation invocation) {
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger modelCalls = new AtomicInteger();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AskingTool("sensitiveLookup", toolExecutions));

        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "resume-fallback-native";
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }

                    @Override
                    public boolean supportsNativeStructuredOutputWithTools() {
                        return true;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int call = modelCalls.incrementAndGet();
                        if (call == 1) {
                            assertFalse(containsGenerateResponse(tools));
                            return Flux.just(
                                    toolUseResponse("ask-fb-1", "sensitiveLookup", "rec-9"));
                        }
                        if (call == 2) {
                            assertFalse(containsGenerateResponse(tools));
                            return Flux.just(textResponse("not valid json"));
                        }
                        if (call == 3) {
                            assertTrue(containsGenerateResponse(tools));
                            assertTrue(
                                    messages.stream()
                                            .flatMap(
                                                    m ->
                                                            m
                                                                    .getContentBlocks(
                                                                            ToolResultBlock.class)
                                                                    .stream())
                                            .anyMatch(tr -> "ask-fb-1".equals(tr.getId())),
                                    "Fallback must keep executed tool result");
                            Map<String, Object> input =
                                    Map.of("response", Map.of("answer", "Recovered answer"));
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.<ContentBlock>of(
                                                            ToolUseBlock.builder()
                                                                    .id("gr-1")
                                                                    .name("generate_response")
                                                                    .input(input)
                                                                    .content(
                                                                            JsonUtils.getJsonCodec()
                                                                                    .toJson(input))
                                                                    .build()))
                                            .build());
                        }
                        throw new AssertionError("Unexpected model call: " + call);
                    }
                };

        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("resume-fallback")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(store)
                        .build()) {
            Run paused = invoke(agent, INPUT, invocation);
            assertEquals(GenerateReason.PERMISSION_ASKING, paused.result().getGenerateReason());
            ToolUseBlock asking = paused.result().getContentBlocks(ToolUseBlock.class).get(0);

            Run resumed = invoke(agent, List.of(confirmMsg(true, asking, null)), invocation);
            assertEquals(1, toolExecutions.get(), "Approved tool must execute only once");
            assertEquals(3, modelCalls.get());
            assertEquals(
                    "Recovered answer", resumed.result().getStructuredData(Answer.class).answer());
        }
    }

    @Test
    void permissionAskingResumeWithoutConfirmResultDoesNotTriggerFallback() {
        AtomicInteger modelCalls = new AtomicInteger();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AskingTool("sensitiveLookup", new AtomicInteger()));
        Model model =
                nativeModel(
                        modelCalls,
                        tools -> toolUseResponse("ask-req", "sensitiveLookup", "rec-1"));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("missing-confirm")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .build()) {
            Msg paused = agent.call(INPUT, Answer.class).block(TIMEOUT);
            assertNotNull(paused);
            assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());

            IllegalStateException thrown =
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    agent.call(
                                                    List.of(new UserMessage("proceed without")),
                                                    Answer.class)
                                            .block(TIMEOUT));
            assertTrue(thrown.getMessage().contains("ASKING"));
            assertEquals(1, modelCalls.get(), "Invalid resume must not trigger fallback");
        }
    }

    @ParameterizedTest
    @EnumSource(Invocation.class)
    void returnDirectToolPreservesRawResultWithoutFallback(Invocation invocation) {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new ReturnDirectTool("directLookup", toolExecutions));
        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return toolUseResponse("tc-rd", "directLookup", "q-rd");
                        });

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("return-direct")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .build()) {
            Run run = invoke(agent, INPUT, invocation);
            assertNotNull(run.result());
            assertEquals(GenerateReason.TOOL_RETURN_DIRECT, run.result().getGenerateReason());
            assertFalse(run.result().hasStructuredData());
            assertEquals("direct:q-rd", run.result().getTextContent());
            assertEquals(1, modelCalls.get());
            assertEquals(1, toolExecutions.get());
        }
    }

    @ParameterizedTest
    @EnumSource(Invocation.class)
    void maxIterationsPreservesPartialContextWithoutFallback(Invocation invocation) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AllowingTool("fetchData", new AtomicInteger()));
        MaxIterModel model = new MaxIterModel();
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("max-iter-agent")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(store)
                        .maxIters(1)
                        .build()) {
            Run run = invoke(agent, INPUT, invocation);
            assertNotNull(run.result());
            assertEquals(GenerateReason.MAX_ITERATIONS, run.result().getGenerateReason());
            assertFalse(run.result().hasStructuredData());
            assertEquals(
                    2,
                    model.requests.get(),
                    "Expected reasoning + summary calls only, without fallback");
            assertFalse(model.sawGenerateResponseTool);
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }
    }

    static Stream<Arguments> summaryBoundaryModes() {
        List<Arguments> modes = new ArrayList<>();
        for (Invocation invocation : Invocation.values()) {
            for (String kind : List.of("paused", "journal", "action_obs", "wrapped_interrupt")) {
                modes.add(Arguments.of(invocation, kind));
            }
        }
        return modes.stream();
    }

    @ParameterizedTest(name = "{0}, kind={1}")
    @MethodSource("summaryBoundaryModes")
    void summarizingBoundaryExceptionsRethrowInsteadOfMaskingAsSummaryFailed(
            Invocation invocation, String kind) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AllowingTool("fetchData", new AtomicInteger()));
        AtomicInteger modelCalls = new AtomicInteger();
        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            int call = modelCalls.get();
                            if (call == 1) {
                                return toolUseResponse("tc-sum", "fetchData", "item");
                            }
                            throw switch (kind) {
                                case "paused" -> new AgentExecutionHost.Paused();
                                case "journal" -> new JournalException("summary checkpoint fail");
                                case "action_obs" ->
                                        new ActionObservationException(
                                                new IllegalStateException("summary obs fail"));
                                case "wrapped_interrupt" ->
                                        new RuntimeException(
                                                new RuntimeException(
                                                        new InterruptedException("sum-int")));
                                default -> new IllegalStateException(kind);
                            };
                        });

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("summary-boundary")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .maxIters(1)
                        .build()) {
            if ("paused".equals(kind)) {
                Msg res = invoke(agent, INPUT, invocation).result();
                assertNotNull(res);
                assertEquals(GenerateReason.HOST_PAUSED, res.getGenerateReason());
                assertFalse(res.hasStructuredData());
            } else if ("wrapped_interrupt".equals(kind)) {
                Msg res = invoke(agent, INPUT, invocation).result();
                assertNotNull(res);
                assertEquals(GenerateReason.INTERRUPTED, res.getGenerateReason());
                assertFalse(res.hasStructuredData());
            } else if ("action_obs".equals(kind)) {
                RuntimeException thrown =
                        assertThrows(
                                RuntimeException.class, () -> invoke(agent, INPUT, invocation));
                assertTrue(ActionObservationException.causedBy(thrown));
                assertEquals(
                        List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL),
                        rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
            } else {
                RuntimeException thrown =
                        assertThrows(
                                RuntimeException.class, () -> invoke(agent, INPUT, invocation));
                assertTrue(JournalException.causedBy(thrown));
                assertEquals(
                        List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL),
                        rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
            }
            assertEquals(2, modelCalls.get(), "Summary boundary error must not trigger fallback");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "call:journal",
                "call:action_obs",
                "call:paused",
                "stream:journal",
                "stream:action_obs",
                "stream:paused",
                "fallback:journal"
            })
    void plainCallAndStreamPreserveSummaryFailedContractOnSummaryBoundaryErrors(String mode) {
        String[] parts = mode.split(":");
        String path = parts[0];
        String kind = parts[1];
        boolean nonNativeFallback = "fallback".equals(path);

        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AllowingTool("fetchData", new AtomicInteger()));
        AtomicInteger modelCalls = new AtomicInteger();
        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return nonNativeFallback ? "fallback-summary-model" : "plain-summary-model";
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return !nonNativeFallback;
                    }

                    @Override
                    public boolean supportsNativeStructuredOutputWithTools() {
                        return !nonNativeFallback;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int call = modelCalls.incrementAndGet();
                        if (call == 1) {
                            return Flux.just(toolUseResponse("tc-plain-sum", "fetchData", "item"));
                        }
                        throw switch (kind) {
                            case "journal" -> new JournalException("summary journal failure");
                            case "action_obs" ->
                                    new ActionObservationException(
                                            new IllegalStateException("summary obs failure"));
                            case "paused" -> new AgentExecutionHost.Paused();
                            default -> new IllegalStateException(kind);
                        };
                    }
                };

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("plain-summary-contract")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .maxIters(1)
                        .build()) {
            Msg result;
            if ("stream".equals(path)) {
                result =
                        agent.streamEvents(INPUT)
                                .ofType(AgentResultEvent.class)
                                .map(AgentResultEvent::getResult)
                                .last()
                                .block(TIMEOUT);
            } else if (nonNativeFallback) {
                result = agent.call(INPUT, Answer.class).block(TIMEOUT);
            } else {
                result = agent.call(INPUT).block(TIMEOUT);
            }
            assertNotNull(result);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(
                    Boolean.TRUE, result.getMetadata().get(MessageMetadataKeys.SUMMARY_FAILED));
            assertTrue(result.getTextContent().contains("Error generating summary"));
            assertEquals(2, modelCalls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopHooksAndAllToolsDeniedPreserveReasonWithoutFallback(boolean streamingSchema) {
        Invocation inv = streamingSchema ? Invocation.STREAM_SCHEMA : Invocation.CALL_CLASS;

        // 1. PostReasoningEvent.stopAgent() -> REASONING_STOP_REQUESTED
        AtomicInteger calls1 = new AtomicInteger();
        Model reasoningStopModel =
                nativeModel(
                        calls1,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return textResponse("partial reasoning");
                        });
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("reasoning-stop")
                        .model(reasoningStopModel)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostReasoningEvent pre) {
                                            pre.stopAgent();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build()) {
            Msg result = invoke(agent, INPUT, inv).result();
            assertEquals(GenerateReason.REASONING_STOP_REQUESTED, result.getGenerateReason());
            assertFalse(result.hasStructuredData());
            assertEquals(1, calls1.get());
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }

        // 2. PostActingEvent.stopAgent() -> ACTING_STOP_REQUESTED
        AtomicInteger calls2 = new AtomicInteger();
        Toolkit toolkit2 = new Toolkit();
        toolkit2.registerAgentTool(new AllowingTool("fetchData", new AtomicInteger()));
        Model actingStopModel =
                nativeModel(
                        calls2,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return toolUseResponse("tc-act", "fetchData", "q1");
                        });
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("acting-stop")
                        .model(actingStopModel)
                        .toolkit(toolkit2)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostActingEvent pa) {
                                            pa.stopAgent();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build()) {
            Msg result = invoke(agent, INPUT, inv).result();
            assertEquals(GenerateReason.ACTING_STOP_REQUESTED, result.getGenerateReason());
            assertFalse(result.hasStructuredData());
            assertEquals(1, calls2.get());
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }

        // 3. Middleware RequestStopEvent -> MIDDLEWARE_STOP_REQUESTED
        AtomicInteger calls3 = new AtomicInteger();
        Model mwStopModel =
                nativeModel(
                        calls3,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return textResponse("checked");
                        });
        MiddlewareBase stopReasoningMiddleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of(ExtensionPoint.ON_REASONING);
                    }

                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .concatWithValues(
                                        new RequestStopEvent(
                                                "policy pause",
                                                GenerateReason.MIDDLEWARE_STOP_REQUESTED));
                    }
                };
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("mw-stop")
                        .model(mwStopModel)
                        .middleware(stopReasoningMiddleware)
                        .build()) {
            Msg result = invoke(agent, INPUT, inv).result();
            assertEquals(GenerateReason.MIDDLEWARE_STOP_REQUESTED, result.getGenerateReason());
            assertFalse(result.hasStructuredData());
            assertEquals(1, calls3.get());
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }

        // 4. All tools denied + RequestStopEvent -> ALL_TOOLS_DENIED
        AtomicInteger calls4 = new AtomicInteger();
        AtomicInteger deniedToolExecutions = new AtomicInteger();
        Toolkit toolkit4 = new Toolkit();
        toolkit4.registerAgentTool(new AskingTool("sensitiveLookup", deniedToolExecutions));
        Model denyModel =
                nativeModel(
                        calls4,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return toolUseResponse("tc-deny", "sensitiveLookup", "secret");
                        });
        MiddlewareBase stopOnAllDeniedMiddleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of(ExtensionPoint.ON_ACTING);
                    }

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .concatMap(
                                        ev ->
                                                ev instanceof AllToolsDeniedEvent
                                                        ? Flux.just(
                                                                ev,
                                                                new RequestStopEvent(
                                                                        "denied by user",
                                                                        GenerateReason
                                                                                .ALL_TOOLS_DENIED))
                                                        : Flux.just(ev));
                    }
                };
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("all-denied")
                        .model(denyModel)
                        .toolkit(toolkit4)
                        .middleware(stopOnAllDeniedMiddleware)
                        .build()) {
            Msg paused = invoke(agent, INPUT, inv).result();
            assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
            ToolUseBlock asking = paused.getContentBlocks(ToolUseBlock.class).get(0);

            Msg deniedResult =
                    invoke(agent, List.of(confirmMsg(false, asking, "not permitted")), inv)
                            .result();
            assertEquals(GenerateReason.ALL_TOOLS_DENIED, deniedResult.getGenerateReason());
            assertFalse(deniedResult.hasStructuredData());
            assertEquals(1, calls4.get(), "Denying all tools must not fall back to another call");
            assertEquals(0, deniedToolExecutions.get());
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }
    }

    @ParameterizedTest
    @EnumSource(Invocation.class)
    void hostPauseDoesNotWipeContextOrFallBackAndPersistsStore(Invocation invocation) {
        AtomicInteger modelCalls = new AtomicInteger();
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        Model pausingModel =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "pausing-native";
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelCalls.incrementAndGet();
                        assertFalse(containsGenerateResponse(tools));
                        return Flux.error(new AgentExecutionHost.Paused());
                    }
                };

        ReActAgent.Builder builder =
                ReActAgent.builder().name("host-paused").model(pausingModel).stateStore(store);
        try (ReActAgent agent = builder.build()) {
            Msg result = invoke(agent, INPUT, invocation).result();
            assertNotNull(result);
            assertEquals(GenerateReason.HOST_PAUSED, result.getGenerateReason());
            assertFalse(result.hasStructuredData());
            assertEquals(1, modelCalls.get());
            assertEquals(
                    List.of(MsgRole.USER),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }
        try (ReActAgent restored = builder.build()) {
            assertEquals(
                    List.of(MsgRole.USER),
                    rolesOf(restored.getAgentState(null, SESSION_ID).getContext()),
                    "Paused call must persist state to store via saveStateAfterCallFailure");
        }
    }

    @ParameterizedTest
    @EnumSource(Invocation.class)
    void wrappedInterruptedExceptionTriggersHandleInterruptWithoutFallbackOrContextWipe(
            Invocation invocation) {
        AtomicInteger modelCalls = new AtomicInteger();
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        Model interruptedModel =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "interrupted-native";
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelCalls.incrementAndGet();
                        assertFalse(containsGenerateResponse(tools));
                        return Flux.error(
                                new RuntimeException(
                                        new RuntimeException(
                                                new InterruptedException(
                                                        "deeply wrapped interrupt"))));
                    }
                };

        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("wrapped-interrupt")
                        .model(interruptedModel)
                        .stateStore(store);
        try (ReActAgent agent = builder.build()) {
            Msg result = invoke(agent, INPUT, invocation).result();
            assertNotNull(result);
            assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
            assertFalse(result.hasStructuredData());
            assertEquals(1, modelCalls.get(), "Interrupted execution must not fall back");
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }
        try (ReActAgent restored = builder.build()) {
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(restored.getAgentState(null, SESSION_ID).getContext()));
        }
    }

    @Test
    void userInterruptWithPendingToolReconcilesAndPreservesContextWithoutFallback() {
        AtomicInteger modelCalls = new AtomicInteger();
        Toolkit toolkit = new Toolkit();
        AtomicInteger toolExecutions = new AtomicInteger();
        toolkit.registerAgentTool(new AllowingTool("slowTool", toolExecutions));
        AtomicBoolean interruptOnTool = new AtomicBoolean(true);

        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "interrupt-tool-native";
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }

                    @Override
                    public boolean supportsNativeStructuredOutputWithTools() {
                        return true;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelCalls.incrementAndGet();
                        assertFalse(containsGenerateResponse(tools));
                        return Flux.just(toolUseResponse("tc-int", "slowTool", "arg"));
                    }
                };

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("tool-interrupt")
                        .model(model)
                        .toolkit(toolkit)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return Set.of(ExtensionPoint.ON_REASONING);
                                    }

                                    @Override
                                    public Flux<AgentEvent> onReasoning(
                                            Agent a,
                                            RuntimeContext ctx,
                                            ReasoningInput input,
                                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                                        return next.apply(input)
                                                .doOnComplete(
                                                        () -> {
                                                            if (interruptOnTool.compareAndSet(
                                                                    true, false)) {
                                                                ((ReActAgent) a).interrupt(ctx);
                                                            }
                                                        });
                                    }
                                })
                        .build()) {
            Msg result = agent.call(INPUT, Answer.class).block(TIMEOUT);
            assertNotNull(result);
            assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
            assertEquals(1, modelCalls.get());
            assertEquals(0, toolExecutions.get());
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState().getContext()),
                    "User msg, dangling tool_use, synthesized tool error, and recovery msg"
                            + " should all be preserved");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void journalExceptionPropagatesWithoutFallbackOrContextWipe(boolean streaming) {
        AtomicInteger modelCalls = new AtomicInteger();
        var backing = new InMemoryThreadJournalStore();
        ThreadJournalStore failingJournal =
                (key, context) ->
                        new ThreadJournal() {
                            final ThreadJournal delegate = backing.open(key, context);

                            @Override
                            public Head head() {
                                return delegate.head();
                            }

                            @Override
                            public Writer acquire(String owner, Duration lease) {
                                return delegate.acquire(owner, lease);
                            }

                            @Override
                            public void renew(Writer writer, Duration lease) {
                                delegate.renew(writer, lease);
                            }

                            @Override
                            public void release(Writer writer) {
                                delegate.release(writer);
                            }

                            @Override
                            public List<JournalEvent> readAfter(long seq, int limit) {
                                return delegate.readAfter(seq, limit);
                            }

                            @Override
                            public Head commit(
                                    Writer writer, String id, long seq, List<JournalEvent> events) {
                                if (events.stream()
                                        .anyMatch(
                                                e ->
                                                        "state/checkpoint".equals(e.type())
                                                                && "state_save"
                                                                        .equals(
                                                                                e.data()
                                                                                        .get(
                                                                                                "reason")))) {
                                    throw new JournalException("state checkpoint failed");
                                }
                                return delegate.commit(writer, id, seq, events);
                            }
                        };

        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return textResponse("{\"answer\":\"ok\"}");
                        });

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("journal-fail")
                        .model(model)
                        .threadJournalStore(failingJournal)
                        .build()) {
            Throwable thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    invoke(
                                            agent,
                                            INPUT,
                                            streaming
                                                    ? Invocation.STREAM_SCHEMA
                                                    : Invocation.CALL_CLASS));
            assertTrue(JournalException.causedBy(thrown));
            assertTrue(hasCauseMessage(thrown, "state checkpoint failed"));
            assertEquals(1, modelCalls.get(), "JournalException must not trigger fallback");
            assertEquals(
                    List.of(MsgRole.USER),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()),
                    "Previously committed journal entries must remain intact");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actionObservationExceptionPropagatesAndPreservesContextWithoutFallback(boolean streaming) {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AllowingTool("observedTool", toolExecutions));
        ActionObserver failingObserver =
                (observation, result) ->
                        observation.status() == ActionObservation.Status.STARTED
                                ? Mono.empty()
                                : Mono.error(new IllegalStateException("ack failed"));

        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return toolUseResponse("tc-obs", "observedTool", "v1");
                        });

        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId(SESSION_ID)
                        .put(ActionObserver.CONTEXT_KEY, failingObserver)
                        .build();

        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("obs-fail")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(store);
        try (ReActAgent agent = builder.build()) {
            Throwable thrown =
                    assertThrows(
                            RuntimeException.class,
                            () -> {
                                if (streaming) {
                                    agent.streamEvents(INPUT, SCHEMA, ctx)
                                            .collectList()
                                            .block(TIMEOUT);
                                } else {
                                    agent.call(INPUT, Answer.class, ctx).block(TIMEOUT);
                                }
                            });
            assertTrue(ActionObservationException.causedBy(thrown));
            assertNotNull(thrown.getCause());
            assertEquals("ack failed", thrown.getCause().getMessage());
            assertEquals(1, modelCalls.get(), "ActionObservationException must not fallback");
            assertEquals(1, toolExecutions.get(), "Observed tool must not be replayed on fallback");
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState(null, SESSION_ID).getContext()));
        }
        try (ReActAgent restored = builder.build()) {
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(restored.getAgentState(null, SESSION_ID).getContext()),
                    "Context must remain persisted in store after ActionObservationException");
        }
    }

    @Test
    void concurrentSessionModificationOnFinalSavePropagatesWithoutFallback() {
        AtomicInteger modelCalls = new AtomicInteger();
        InMemoryAgentStateStore conflictingStore =
                new InMemoryAgentStateStore() {
                    @Override
                    public long saveIfVersion(
                            String userId,
                            String sessionId,
                            String key,
                            State value,
                            long expectedVersion) {
                        throw new ConcurrentSessionModificationException(
                                userId, sessionId, key, expectedVersion);
                    }
                };
        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return textResponse("{\"answer\":\"done\"}");
                        });

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("cas-conflict")
                        .model(model)
                        .stateStore(conflictingStore)
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build()) {
            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () -> agent.call(INPUT, Answer.class).block(TIMEOUT));
            assertInstanceOf(ConcurrentSessionModificationException.class, thrown);
            assertEquals(
                    1, modelCalls.get(), "CAS conflict on state save must not trigger fallback");
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState().getContext()));
        }
    }

    @Test
    void concurrentSessionModificationInsideDoCallInnerSkipsFallback() {
        AtomicInteger modelCalls = new AtomicInteger();
        InMemoryAgentStateStore conflictingStore =
                new InMemoryAgentStateStore() {
                    @Override
                    public long saveIfVersion(
                            String userId,
                            String sessionId,
                            String key,
                            State value,
                            long expectedVersion) {
                        throw new ConcurrentSessionModificationException(
                                userId, sessionId, key, expectedVersion);
                    }
                };
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AskingTool("sensitiveLookup", new AtomicInteger()));
        Model model =
                nativeModel(
                        modelCalls,
                        tools -> {
                            assertFalse(containsGenerateResponse(tools));
                            return toolUseResponse("ask-cas", "sensitiveLookup", "rec-cas");
                        });

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("cas-inner-conflict")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(conflictingStore)
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build()) {
            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () -> agent.call(INPUT, Answer.class).block(TIMEOUT));
            assertInstanceOf(ConcurrentSessionModificationException.class, thrown);
            assertEquals(
                    1,
                    modelCalls.get(),
                    "CAS conflict during PERMISSION_ASKING state save inside doCallInner must not"
                            + " trigger fallback");
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT),
                    rolesOf(agent.getAgentState().getContext()));
        }
    }

    private void assertConfirmedResume(
            ReActAgent agent,
            ScriptedNativeModel model,
            AtomicInteger toolExecutions,
            Run paused,
            Invocation invocation) {
        ToolUseBlock asking = paused.result().getContentBlocks(ToolUseBlock.class).get(0);
        Run resumed = invoke(agent, List.of(confirmMsg(true, asking, null)), invocation);
        assertEquals(1, toolExecutions.get());
        assertEquals(2, model.requests.get());
        assertFalse(model.sawGenerateResponseTool);
        assertEquals(APPROVED_ANSWER, resumed.result().getStructuredData(Answer.class).answer());
        if (isStreaming(invocation)) {
            List<UserConfirmResultEvent> confirms =
                    eventsOf(resumed.events(), UserConfirmResultEvent.class);
            assertEquals(1, confirms.size());
            assertEquals("ask-1", confirms.get(0).getConfirmResults().get(0).getToolCall().getId());
        }
    }

    private static Run invoke(ReActAgent agent, List<Msg> input, Invocation invocation) {
        RuntimeContext context = RuntimeContext.builder().sessionId(SESSION_ID).build();
        return switch (invocation) {
            case CALL_CLASS ->
                    new Run(agent.call(input, Answer.class, context).block(TIMEOUT), List.of());
            case CALL_SCHEMA ->
                    new Run(agent.call(input, SCHEMA, context).block(TIMEOUT), List.of());
            case STREAM_CLASS, STREAM_SCHEMA -> stream(agent, input, invocation);
        };
    }

    private static Run stream(ReActAgent agent, List<Msg> input, Invocation invocation) {
        RuntimeContext context = RuntimeContext.builder().sessionId(SESSION_ID).build();
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        Flux<AgentEvent> stream =
                invocation == Invocation.STREAM_CLASS
                        ? agent.streamEvents(input, Answer.class, context)
                        : agent.streamEvents(input, SCHEMA, context);
        Msg result =
                stream.doOnNext(events::add)
                        .ofType(AgentResultEvent.class)
                        .map(AgentResultEvent::getResult)
                        .last()
                        .block(TIMEOUT);
        return new Run(result, List.copyOf(events));
    }

    private static boolean isStreaming(Invocation invocation) {
        return invocation == Invocation.STREAM_CLASS || invocation == Invocation.STREAM_SCHEMA;
    }

    private static List<MsgRole> rolesOf(List<Msg> messages) {
        return messages.stream().map(Msg::getRole).toList();
    }

    private static <T extends AgentEvent> List<T> eventsOf(List<AgentEvent> events, Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    private static boolean containsGenerateResponse(List<ToolSchema> tools) {
        return tools != null
                && tools.stream().anyMatch(t -> "generate_response".equals(t.getName()));
    }

    private static Msg confirmMsg(boolean confirmed, ToolUseBlock toolCall, String reason) {
        Map<String, Object> meta = new HashMap<>();
        meta.put(
                Msg.METADATA_CONFIRM_RESULTS,
                List.of(new ConfirmResult(confirmed, toolCall, null, reason)));
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .textContent("[confirm]")
                .metadata(meta)
                .build();
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.<ContentBlock>of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static ChatResponse toolUseResponse(String toolId, String toolName, String query) {
        return ChatResponse.builder()
                .content(
                        List.<ContentBlock>of(
                                ToolUseBlock.builder()
                                        .id(toolId)
                                        .name(toolName)
                                        .input(Map.of("query", query))
                                        .build()))
                .build();
    }

    private static Model nativeModel(
            AtomicInteger calls, Function<List<ToolSchema>, ChatResponse> responder) {
        return new Model() {
            @Override
            public String getModelName() {
                return "native-test-model";
            }

            @Override
            public boolean supportsNativeStructuredOutput() {
                return true;
            }

            @Override
            public boolean supportsNativeStructuredOutputWithTools() {
                return true;
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                calls.incrementAndGet();
                return Flux.just(responder.apply(tools));
            }
        };
    }

    private record Run(Msg result, List<AgentEvent> events) {}

    private static final class ScriptedNativeModel implements Model {
        final AtomicInteger requests = new AtomicInteger();
        volatile boolean sawGenerateResponseTool;

        @Override
        public String getModelName() {
            return "scripted-native";
        }

        @Override
        public boolean supportsNativeStructuredOutput() {
            return true;
        }

        @Override
        public boolean supportsNativeStructuredOutputWithTools() {
            return true;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (containsGenerateResponse(tools)) {
                sawGenerateResponseTool = true;
            }
            int call = requests.incrementAndGet();
            if (call == 1) {
                return Flux.just(toolUseResponse("ask-1", "sensitiveLookup", "record-42"));
            }
            assertTrue(
                    messages.stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .anyMatch(tr -> "ask-1".equals(tr.getId())),
                    "Confirmed resume must include executed tool result");
            return Flux.just(textResponse("{\"answer\":\"" + APPROVED_ANSWER + "\"}"));
        }
    }

    private static final class MaxIterModel implements Model {
        final AtomicInteger requests = new AtomicInteger();
        volatile boolean sawGenerateResponseTool;

        @Override
        public String getModelName() {
            return "max-iter-native";
        }

        @Override
        public boolean supportsNativeStructuredOutput() {
            return true;
        }

        @Override
        public boolean supportsNativeStructuredOutputWithTools() {
            return true;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (containsGenerateResponse(tools)) {
                sawGenerateResponseTool = true;
            }
            int call = requests.incrementAndGet();
            if (call == 1) {
                return Flux.just(toolUseResponse("tc-max", "fetchData", "item"));
            }
            return Flux.just(textResponse("Reached iteration limit before finishing JSON."));
        }
    }

    private static final class AskingTool extends ToolBase {
        private final AtomicInteger executions;

        AskingTool(String name, AtomicInteger executions) {
            super(
                    name,
                    "asks for confirmation",
                    schemaFor(),
                    false,
                    true,
                    false,
                    null,
                    false,
                    false);
            this.executions = executions;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.ask("confirm " + getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text("executed:" + q));
        }
    }

    private static final class AllowingTool extends ToolBase {
        private final AtomicInteger executions;

        AllowingTool(String name, AtomicInteger executions) {
            super(name, "allows execution", schemaFor(), false, true, false, null, false, false);
            this.executions = executions;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.allow("allow " + getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text("ok:" + q));
        }
    }

    private static boolean hasCauseMessage(Throwable error, String expected) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (expected.equals(cur.getMessage())) {
                return true;
            }
            if (cur.getCause() == cur) {
                break;
            }
        }
        return false;
    }

    private static final class ReturnDirectTool extends ToolBase {
        private final AtomicInteger executions;

        ReturnDirectTool(String name, AtomicInteger executions) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description("returns directly")
                            .inputSchema(schemaFor())
                            .readOnly(true)
                            .concurrencySafe(true)
                            .returnDirect(true));
            this.executions = executions;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.allow("allow " + getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text("direct:" + q));
        }
    }

    private static Map<String, Object> schemaFor() {
        return Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")));
    }
}
