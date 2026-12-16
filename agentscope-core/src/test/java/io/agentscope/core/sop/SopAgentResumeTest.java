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
package io.agentscope.core.sop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AllToolsDeniedEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class SopAgentResumeTest {

    private static final String LOOKUP_ID = "call-1";
    private final SopInput request =
            new SopInput.Messages(List.of(new UserMessage("Read a record")));
    private final AtomicInteger lookups = new AtomicInteger();

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void resumesOnlyAfterTheUserDecides(boolean nativeOutput, boolean confirmed) {
        MockModel model = model(nativeOutput);
        try (ReActAgent delegate = agent(localLookup(true), model)) {
            var resumed = decide(SopAgent.from(delegate), model, confirmed);
            assertHandover(model, resumed, confirmed ? "local record" : "declined");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nativeFailureRetriesOnlyGenerationAfterApproval(boolean requestFailed) {
        AtomicInteger calls = new AtomicInteger();
        MockModel model =
                model(
                        true,
                        messages -> {
                            if (calls.incrementAndGet() != 2) {
                                return reply(messages, false);
                            }
                            if (requestFailed) {
                                throw new IllegalStateException("response_format unsupported");
                            }
                            return TextBlock.builder().text("invalid JSON").build();
                        });
        try (ReActAgent delegate = agent(localLookup(true), model)) {
            var resumed = decide(SopAgent.from(delegate), model, true);
            assertEquals(3, model.getCallCount());
            var result = only(resumed, AgentResultEvent.class).getResult();
            assertEquals(new Handover("local record"), result.getStructuredData(Handover.class));
        }
    }

    @Test
    void directToolOutputDoesNotTriggerAnotherModelCall() {
        MockModel model = model(true);
        try (ReActAgent delegate = agent(localLookup(false, true), model)) {
            var events = invoke(SopAgent.from(delegate), request);
            Msg result = only(events, AgentResultEvent.class).getResult();
            assertEquals(GenerateReason.TOOL_RETURN_DIRECT, result.getGenerateReason());
            assertEquals("local record", result.getTextContent());
            assertEquals(1, lookups.get());
            assertEquals(1, model.getCallCount());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void finalAnswerFailureKeepsTheConsumedReply(
            boolean nativeOutput, boolean local, @TempDir Path root) {
        var failure = new IllegalStateException("Final answer check failed");
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext context, FinalAnswerInput input) {
                        return Mono.error(failure);
                    }
                };
        MockModel model = model(nativeOutput);
        try (ReActAgent delegate =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .middleware(gate)
                        .stateStore(new JsonFileAgentStateStore(root))
                        .build()) {
            SopAgent sop = SopAgent.from(delegate);
            var paused = invoke(sop, request);
            SopInput reply = answerRequest(paused, local, "external record");

            assertSame(
                    failure, assertThrows(IllegalStateException.class, () -> invoke(sop, reply)));
            delegate.clearStateCache();
            assertThrows(IllegalStateException.class, () -> invoke(sop, reply));
            assertEquals(local ? 1 : 0, lookups.get());
            assertEquals(2, model.getCallCount());
            var saved =
                    delegate.getAgentState("alice", "report").getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(result -> LOOKUP_ID.equals(result.getId()))
                            .map(result -> ((TextBlock) result.getOutput().get(0)).getText())
                            .toList();
            assertEquals(List.of(local ? "local record" : "external record"), saved);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void reusedToolIdRejectsThePreviousRoundsReply(boolean nativeOutput, boolean local) {
        var calls = new AtomicInteger();
        MockModel model =
                model(
                        nativeOutput,
                        messages -> {
                            int call = calls.incrementAndGet();
                            if (call == 1 || call == 3) {
                                return new ToolUseBlock(
                                        LOOKUP_ID,
                                        "lookup",
                                        Map.of("record", call == 1 ? "A" : "B"));
                            }
                            return reply(messages, nativeOutput);
                        });
        try (ReActAgent delegate = agent(local ? localLookup(true) : externalLookup(), model)) {
            SopAgent sop = SopAgent.from(delegate);
            var first = answerRequest(invoke(sop, request), local, "A");
            assertHandover(model, invoke(sop, first), "A");
            var second = answerRequest(invoke(sop, request), local, "B");

            assertThrows(IllegalStateException.class, () -> invoke(sop, first));
            assertEquals(3, model.getCallCount());
            assertEquals(local ? 1 : 0, lookups.get());

            var resumed = invoke(sop, second);
            var result = only(resumed, AgentResultEvent.class).getResult();
            assertEquals(new Handover("B"), result.getStructuredData(Handover.class));
            assertEquals(4, model.getCallCount());
            assertEquals(local ? 2 : 0, lookups.get());
        }
    }

    private static SopInput answerRequest(List<AgentEvent> paused, boolean local, String output) {
        if (local) {
            var ask = only(paused, RequireUserConfirmEvent.class);
            return new SopInput.Confirmations(
                    ask.getReplyId(), List.of(new ConfirmResult(true, ask.getToolCalls().get(0))));
        }
        var ask = only(paused, RequireExternalExecutionEvent.class);
        ToolUseBlock call = ask.getToolCalls().get(0);
        return new SopInput.ExternalResults(
                ask.getReplyId(),
                List.of(
                        ToolResultBlock.success(output)
                                .withIdAndName(call.getId(), call.getName())));
    }

    @Test
    void middlewareErrorsAreNotRetriedAsInvalidAnswers() {
        AtomicInteger attempts = new AtomicInteger();
        MiddlewareBase middleware =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        attempts.incrementAndGet();
                        return Flux.error(new IllegalStateException("blocked"));
                    }
                };
        MockModel model = model(true);
        try (ReActAgent delegate = agent(localLookup(false), model, middleware)) {
            var error =
                    assertThrows(
                            IllegalStateException.class,
                            () -> invoke(SopAgent.from(delegate), request));
            assertEquals("blocked", error.getMessage());
            assertEquals(1, attempts.get());
            assertEquals(0, model.getCallCount());
        }
    }

    @Test
    void stoppingAfterAnExecutedToolDoesNotRepeatIt() {
        MockModel model = model(true);
        try (ReActAgent delegate = agent(localLookup(false), model, new StopAfterActing())) {
            var events = invoke(SopAgent.from(delegate), request);
            assertEquals(1, lookups.get());
            assertEquals(1, model.getCallCount());
            assertEquals(
                    GenerateReason.MIDDLEWARE_STOP_REQUESTED,
                    only(events, AgentResultEvent.class).getResult().getGenerateReason());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stoppingAfterADecisionDoesNotReplayConfirmation(boolean confirmed) {
        MockModel model = model(true);
        try (ReActAgent delegate = agent(localLookup(true), model, new StopAfterActing())) {
            var events = decide(SopAgent.from(delegate), model, confirmed);
            assertEquals(1, model.getCallCount());
            assertEquals(
                    confirmed
                            ? GenerateReason.MIDDLEWARE_STOP_REQUESTED
                            : GenerateReason.ALL_TOOLS_DENIED,
                    only(events, AgentResultEvent.class).getResult().getGenerateReason());
        }
    }

    @Test
    void interruptingAnApprovedReplyDoesNotReplayTheDecision() {
        MockModel model = model(true);
        try (ReActAgent delegate = agent(localLookup(true), model)) {
            SopAgent sop = SopAgent.from(delegate);
            var ask = only(invoke(sop, request), RequireUserConfirmEvent.class);
            var approval = new ConfirmResult(true, ask.getToolCalls().get(0));
            RuntimeContext ctx =
                    RuntimeContext.builder().userId("alice").sessionId("report").build();
            var events =
                    sop.streamEvents(
                                    new SopInput.Confirmations(ask.getReplyId(), List.of(approval)),
                                    Handover.class,
                                    ctx)
                            .concatMap(
                                    event ->
                                            event instanceof ToolResultEndEvent
                                                    ? sop.streamEvents(
                                                            new SopInput.Interrupt(),
                                                            Handover.class,
                                                            ctx)
                                                    : Flux.just(event))
                            .collectList()
                            .block(Duration.ofSeconds(10));
            assertEquals(
                    GenerateReason.INTERRUPTED,
                    only(events, AgentResultEvent.class).getResult().getGenerateReason());
            assertEquals(ask.getReplyId(), only(events, UserConfirmResultEvent.class).getReplyId());
            assertEquals(1, lookups.get());
            assertEquals(1, model.getCallCount());
        }
    }

    private Toolkit localLookup(boolean ask) {
        return localLookup(ask, false);
    }

    private Toolkit localLookup(boolean ask, boolean returnDirect) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("lookup")
                                .description("Read a record")
                                .returnDirect(returnDirect)
                                .inputSchema(Map.of("type", "object"))) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(
                                ask
                                        ? PermissionDecision.ask("Read this record?")
                                        : PermissionDecision.allow("Read this record"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        lookups.incrementAndGet();
                        String record =
                                (String) param.getInput().getOrDefault("record", "local record");
                        return Mono.just(ToolResultBlock.success(record));
                    }
                });
        return toolkit;
    }

    private List<AgentEvent> decide(SopAgent sop, MockModel model, boolean confirmed) {
        var paused = invoke(sop, request);
        var ask = only(paused, RequireUserConfirmEvent.class);
        assertEquals(1, model.getCallCount());
        Msg pending = only(paused, AgentResultEvent.class).getResult();
        assertEquals(GenerateReason.PERMISSION_ASKING, pending.getGenerateReason());
        assertFalse(pending.hasStructuredData());

        ConfirmResult answer =
                new ConfirmResult(
                        confirmed, ask.getToolCalls().get(0), null, confirmed ? null : "declined");
        var resumed = invoke(sop, new SopInput.Confirmations(ask.getReplyId(), List.of(answer)));
        assertEquals(ask.getReplyId(), only(resumed, UserConfirmResultEvent.class).getReplyId());
        assertEquals(confirmed ? 1 : 0, lookups.get());
        return resumed;
    }

    private static Toolkit externalLookup() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("lookup")
                        .description("Read a record")
                        .parameters(Map.of("type", "object"))
                        .build());
        return toolkit;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesWithTheExternalResultForThePendingToolCall(boolean nativeOutput) {
        MockModel model = model(nativeOutput);
        try (ReActAgent delegate = agent(externalLookup(), model)) {
            SopAgent sop = SopAgent.from(delegate);
            var paused = invoke(sop, request);
            var ask = only(paused, RequireExternalExecutionEvent.class);
            assertEquals(1, model.getCallCount());
            Msg pending = only(paused, AgentResultEvent.class).getResult();
            assertEquals(GenerateReason.TOOL_SUSPENDED, pending.getGenerateReason());
            assertFalse(pending.hasStructuredData());

            ToolUseBlock call = ask.getToolCalls().get(0);
            ToolResultBlock result =
                    ToolResultBlock.success("external record")
                            .withIdAndName(call.getId(), call.getName());
            var resumed =
                    invoke(sop, new SopInput.ExternalResults(ask.getReplyId(), List.of(result)));
            assertEquals(
                    ask.getReplyId(),
                    only(resumed, ExternalExecutionResultEvent.class).getReplyId());
            assertHandover(model, resumed, "external record");
        }
    }

    private static MockModel model(boolean nativeOutput) {
        return model(nativeOutput, messages -> reply(messages, nativeOutput));
    }

    private static MockModel model(
            boolean nativeOutput, Function<List<Msg>, ContentBlock> response) {
        return new MockModel(
                messages -> {
                    ContentBlock reply = response.apply(messages);
                    return List.of(ChatResponse.builder().content(List.of(reply)).build());
                }) {
            @Override
            public boolean supportsNativeStructuredOutput() {
                return nativeOutput;
            }
        };
    }

    // Hand over the actual tool result or denial reason received by the model.
    private static ContentBlock reply(List<Msg> messages, boolean nativeOutput) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (result.isSuspended()) {
                    continue;
                }
                String text = ((TextBlock) result.getOutput().get(0)).getText();
                var handover = Map.of("handover", text);
                if (nativeOutput) {
                    return TextBlock.builder()
                            .text(JsonUtils.getJsonCodec().toJson(handover))
                            .build();
                }
                return new ToolUseBlock("done", "generate_response", Map.of("response", handover));
            }
        }
        return new ToolUseBlock(LOOKUP_ID, "lookup", Map.of());
    }

    private static class StopAfterActing implements MiddlewareBase {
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
                    .map(
                            event ->
                                    event instanceof AllToolsDeniedEvent
                                            ? new RequestStopEvent(
                                                    "declined", GenerateReason.ALL_TOOLS_DENIED)
                                            : event)
                    .concatWithValues(new RequestStopEvent("finished acting"));
        }
    }

    private static ReActAgent agent(
            Toolkit toolkit, MockModel model, MiddlewareBase... middleware) {
        return ReActAgent.builder()
                .name("reader")
                .model(model)
                .toolkit(toolkit)
                .middlewares(List.of(middleware))
                .build();
    }

    private static List<AgentEvent> invoke(SopAgent sop, SopInput input) {
        RuntimeContext context =
                RuntimeContext.builder().userId("alice").sessionId("report").build();
        return sop.streamEvents(input, Handover.class, context)
                .collectList()
                .block(Duration.ofSeconds(10));
    }

    private static <T extends AgentEvent> T only(List<AgentEvent> events, Class<T> type) {
        List<T> matches = events.stream().filter(type::isInstance).map(type::cast).toList();
        assertEquals(1, matches.size(), type.getSimpleName());
        return matches.get(0);
    }

    private static void assertHandover(MockModel model, List<AgentEvent> events, String expected) {
        assertEquals(2, model.getCallCount());
        var result = only(events, AgentResultEvent.class).getResult();
        assertEquals(new Handover(expected), result.getStructuredData(Handover.class));
    }
}
