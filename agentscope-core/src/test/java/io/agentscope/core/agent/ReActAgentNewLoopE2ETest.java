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
import io.agentscope.core.event.AgentEventEmitter;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolProgressEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * End-to-end ReAct loop: tool-use → tool-result → text-terminate, with two tools and a recording
 * middleware. Verifies the canonical event order and the final reply text.
 */
class ReActAgentNewLoopE2ETest {

    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger(0);
        final AtomicInteger calls = new AtomicInteger(0);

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
            calls.incrementAndGet();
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

    private static ChatResponse toolUseResponse(String id, String name, String q) {
        Map<String, Object> in = new HashMap<>();
        in.put("query", q);
        return ChatResponse.builder()
                .content(
                        List.<ContentBlock>of(
                                ToolUseBlock.builder().id(id).name(name).input(in).build()))
                .build();
    }

    private static final class AlwaysAllowTool extends ToolBase {
        AlwaysAllowTool(String name) {
            super(name, "always allow", schema(), true, true, false, null, false, false);
        }

        private static Map<String, Object> schema() {
            Map<String, Object> s = new HashMap<>();
            s.put("type", "object");
            Map<String, Object> props = new HashMap<>();
            Map<String, Object> q = new HashMap<>();
            q.put("type", "string");
            props.put("query", q);
            s.put("properties", props);
            return s;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState ctx) {
            return Mono.just(PermissionDecision.allow("ok"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text(getName() + ":" + q));
        }
    }

    private static final class ReturningErrorTool extends ToolBase {
        ReturningErrorTool(String name) {
            super(
                    name,
                    "returns structured error",
                    AlwaysAllowTool.schema(),
                    true,
                    true,
                    false,
                    null,
                    false,
                    false);
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState ctx) {
            return Mono.just(PermissionDecision.allow("ok"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.error("probe failed"));
        }
    }

    /** Same as {@link AlwaysAllowTool} but the {@code query} property is required. */
    private static final class RequiredArgTool extends ToolBase {
        RequiredArgTool(String name) {
            super(name, "requires query", requiredSchema(), true, true, false, null, false, false);
        }

        private static Map<String, Object> requiredSchema() {
            Map<String, Object> s = AlwaysAllowTool.schema();
            s.put("required", List.of("query"));
            return s;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState ctx) {
            return Mono.just(PermissionDecision.allow("ok"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(ToolResultBlock.text(getName() + ":" + q));
        }
    }

    private static final class MetadataTool extends ToolBase {
        MetadataTool(String name) {
            super(
                    name,
                    "returns metadata",
                    AlwaysAllowTool.schema(),
                    true,
                    true,
                    false,
                    null,
                    false,
                    false);
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState ctx) {
            return Mono.just(PermissionDecision.allow("ok"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            Object q = param.getInput() == null ? "" : param.getInput().get("query");
            return Mono.just(
                    ToolResultBlock.of(
                            TextBlock.builder().text("meta:" + q).build(),
                            Map.of("source", "meta_tool", "query", q)));
        }
    }

    private static final class RecordingMiddleware implements MiddlewareBase {
        final List<String> trace = new ArrayList<>();

        @Override
        public Set<ExtensionPoint> activePoints() {
            return EnumSet.of(ExtensionPoint.ON_AGENT, ExtensionPoint.ON_ACTING);
        }

        @Override
        public Flux<AgentEvent> onAgent(
                Agent agent,
                RuntimeContext ctx,
                AgentInput input,
                Function<AgentInput, Flux<AgentEvent>> next) {
            trace.add("reply:enter");
            return next.apply(input).doOnComplete(() -> trace.add("reply:exit"));
        }

        @Override
        public Flux<AgentEvent> onActing(
                Agent agent,
                RuntimeContext ctx,
                ActingInput input,
                Function<ActingInput, Flux<AgentEvent>> next) {
            trace.add("acting:enter");
            return next.apply(input).doOnComplete(() -> trace.add("acting:exit"));
        }
    }

    private static final class StripToolEventContextMiddleware implements MiddlewareBase {
        @Override
        public Set<ExtensionPoint> activePoints() {
            return EnumSet.of(ExtensionPoint.ON_ACTING);
        }

        @Override
        public Flux<AgentEvent> onActing(
                Agent agent,
                RuntimeContext ctx,
                ActingInput input,
                Function<ActingInput, Flux<AgentEvent>> next) {
            return next.apply(input)
                    .contextWrite(
                            context ->
                                    context.delete(SubagentEventBus.CONTEXT_KEY)
                                            .delete(AgentEventEmitter.CONTEXT_KEY));
        }
    }

    @Test
    void twoToolReactLoopProducesOrderedEventsAndFinalText() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "search", "alpha")),
                                () -> Flux.just(toolUseResponse("c2", "lookup", "beta")),
                                () -> Flux.just(textResponse("done-final"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new AlwaysAllowTool("search"));
        tk.registerAgentTool(new AlwaysAllowTool("lookup"));

        RecordingMiddleware mw = new RecordingMiddleware();

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .middleware(mw)
                        .build();
        AgentState state = agent.getAgentState();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("find me alpha then beta")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        assertEquals(3, model.calls.get(), "model must be called once per ReAct iteration");

        assertTrue(events.get(0) instanceof AgentStartEvent, "first event must be AgentStartEvent");
        assertTrue(
                events.get(events.size() - 1) instanceof AgentEndEvent,
                "last event must be AgentEndEvent");

        long modelEnds = events.stream().filter(e -> e instanceof ModelCallEndEvent).count();
        assertEquals(3L, modelEnds);

        assertEquals(2L, events.stream().filter(e -> e instanceof ToolCallEndEvent).count());
        long toolResEnds = events.stream().filter(e -> e instanceof ToolResultEndEvent).count();
        assertEquals(2L, toolResEnds);

        events.stream()
                .filter(e -> e instanceof ToolResultEndEvent)
                .forEach(
                        e ->
                                assertEquals(
                                        ToolResultState.SUCCESS,
                                        ((ToolResultEndEvent) e).getState()));

        assertTrue(mw.trace.contains("reply:enter"), mw.trace.toString());
        assertTrue(mw.trace.contains("reply:exit"), mw.trace.toString());
        assertTrue(mw.trace.contains("acting:enter"), mw.trace.toString());
        assertTrue(mw.trace.contains("acting:exit"), mw.trace.toString());

        List<Msg> ctx = state.getContext();
        boolean hasFinalText =
                ctx.stream()
                        .filter(m -> m.getRole() == MsgRole.ASSISTANT)
                        .flatMap(m -> m.getContentBlocks(TextBlock.class).stream())
                        .anyMatch(tb -> tb.getText().equals("done-final"));
        assertTrue(hasFinalText, "final assistant text 'done-final' must be in state.context");
    }

    /**
     * A provider that emits the complete tool call in one chunk without streamed argument
     * fragments (content unset, parsed input only) must not lose its arguments: fabricated
     * empty-object content used to mask the intact input for the content-first consumers —
     * required-parameter validation rejected the call before execution.
     */
    @Test
    void inputOnlySingleChunkToolCallWithRequiredArgsExecutes() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "search", "alpha")),
                                () -> Flux.just(textResponse("done"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new RequiredArgTool("search"));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("find alpha")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        events.stream()
                .filter(e -> e instanceof ToolResultEndEvent)
                .forEach(
                        e ->
                                assertEquals(
                                        ToolResultState.SUCCESS,
                                        ((ToolResultEndEvent) e).getState(),
                                        () -> "events: " + events));

        boolean executedWithArg =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .flatMap(
                                b ->
                                        b.getOutput() == null
                                                ? java.util.stream.Stream.empty()
                                                : b.getOutput().stream())
                        .filter(b -> b instanceof TextBlock)
                        .anyMatch(b -> ((TextBlock) b).getText().contains("search:alpha"));
        assertTrue(executedWithArg, "the tool must run with the argument from the intact input");
    }

    /**
     * An input map that cannot be serialized must not fail the reply stream: the accumulator
     * falls back to empty-object content, so content-first consumers see empty arguments and
     * the required-parameter validation rejects the call with the generic correction message
     * (the pre-fix behavior for this edge, kept recoverable). The turn itself ends normally
     * with a paired error result.
     */
    @Test
    void unserializableInputCompletesTurnWithRecoverableErrorResult() {
        Map<String, Object> in = new HashMap<>();
        in.put("query", "alpha");
        in.put("bad", new Object());
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.<ContentBlock>of(
                                                                        ToolUseBlock.builder()
                                                                                .id("c1")
                                                                                .name("search")
                                                                                .input(in)
                                                                                .build()))
                                                        .build()),
                                () -> Flux.just(textResponse("done"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new RequiredArgTool("search"));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("find alpha")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);
        assertTrue(
                events.get(events.size() - 1) instanceof AgentEndEvent, () -> "events: " + events);
        // The recoverable paired error result for c1 must actually exist.
        ToolResultEndEvent paired =
                events.stream()
                        .filter(e -> e instanceof ToolResultEndEvent)
                        .map(e -> (ToolResultEndEvent) e)
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no ToolResultEndEvent: " + events));
        assertEquals(ToolResultState.ERROR, paired.getState(), () -> "events: " + events);
        assertEquals("c1", paired.getToolCallId(), () -> "events: " + events);
        boolean pairedInContext =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .anyMatch(b -> "c1".equals(b.getId()));
        assertTrue(pairedInContext, "the context must carry the paired error result for c1");
    }

    @Test
    @SuppressWarnings("removal")
    void longSynchronousReasoningLoopCompletes() {
        int rounds = 1024;
        ScriptedModel model =
                new ScriptedModel(
                        Collections.nCopies(rounds, () -> Flux.just(textResponse("done"))));
        Hook repeatReasoning =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostReasoningEvent reasoning
                                && model.calls.get() < rounds) {
                            reasoning.gotoReasoning();
                        }
                        return Mono.just(event);
                    }
                };

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("long-reasoning")
                        .model(model)
                        .maxIters(1)
                        .hook(repeatReasoning)
                        .build()) {
            Msg result = agent.call("start").block(Duration.ofSeconds(10));
            assertNotNull(result);
            assertEquals("done", result.getTextContent());
            assertEquals(rounds, model.calls.get());
        }
    }

    @Test
    void longToolLoopStreamsAllResultsAndCompletes() {
        int rounds = 1024;
        List<Supplier<Flux<ChatResponse>>> responses = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            String callId = "tool-" + i;
            responses.add(() -> Flux.just(toolUseResponse(callId, "search", "alpha")));
        }
        responses.add(() -> Flux.just(textResponse("done")));
        ScriptedModel model = new ScriptedModel(responses);
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new AlwaysAllowTool("search"));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("long-tool-loop")
                        .model(model)
                        .toolkit(toolkit)
                        .maxIters(rounds + 1)
                        .build()) {
            List<AgentEvent> events =
                    agent.streamEvents("start")
                            .filter(
                                    event ->
                                            event instanceof ToolResultEndEvent
                                                    || event instanceof AgentEndEvent)
                            .collectList()
                            .block(Duration.ofSeconds(30));
            assertNotNull(events);
            assertEquals(rounds + 1, model.calls.get());
            assertEquals(rounds + 1, events.size());
            for (int i = 0; i < rounds; i++) {
                ToolResultEndEvent result = (ToolResultEndEvent) events.get(i);
                assertEquals("tool-" + i, result.getToolCallId());
                assertEquals(ToolResultState.SUCCESS, result.getState());
            }
            assertTrue(events.get(rounds) instanceof AgentEndEvent);
        }
    }

    @Test
    void toolReturningErrorBlockEmitsErrorResultEndState() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "failing", "probe")),
                                () -> Flux.just(textResponse("handled"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new ReturningErrorTool("failing"));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("run the failing tool")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        ToolResultEndEvent end =
                events.stream()
                        .filter(ToolResultEndEvent.class::isInstance)
                        .map(ToolResultEndEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, end.getState());
    }

    @Test
    void toolResultMetadataPropagatesToEvents() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "meta", "alpha")),
                                () -> Flux.just(textResponse("done"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new MetadataTool("meta"));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("run meta tool")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        Map<String, Object> expected = Map.of("source", "meta_tool", "query", "alpha");

        events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .forEach(e -> assertEquals(expected, e.getMetadata()));

        events.stream()
                .filter(ToolResultTextDeltaEvent.class::isInstance)
                .map(ToolResultTextDeltaEvent.class::cast)
                .forEach(e -> assertEquals(expected, e.getMetadata()));
    }

    @Test
    void streamEventsRestoresEmitterWhenActingContextLosesEventKeys() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "search", "alpha")),
                                () -> Flux.just(textResponse("done"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new AlwaysAllowTool("search"));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .middleware(new StripToolEventContextMiddleware())
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("find alpha")
                                                .build()))
                        .collectList()
                        .block();

        assertNotNull(events);
        assertEquals(1L, events.stream().filter(ToolResultEndEvent.class::isInstance).count());
        assertTrue(events.get(0) instanceof AgentStartEvent);
        assertTrue(events.get(events.size() - 1) instanceof AgentEndEvent);
    }

    @Test
    void progressAndResultTravelOnTheirOwnEventTypes() {
        List<AgentEvent> events = runWithProgressTool(ToolResultBlock.text("fingerprint enrolled"));

        List<String> progress =
                events.stream()
                        .filter(ToolProgressEvent.class::isInstance)
                        .map(ToolProgressEvent.class::cast)
                        .map(ToolProgressEvent::getText)
                        .toList();
        assertTrue(
                progress.contains("scanning 3 dirs"),
                "the emitted chunk has to reach the stream as progress");

        List<String> resultDeltas =
                events.stream()
                        .filter(ToolResultTextDeltaEvent.class::isInstance)
                        .map(e -> ((ToolResultTextDeltaEvent) e).getDelta())
                        .toList();
        assertEquals(
                List.of("fingerprint enrolled"),
                resultDeltas,
                "deltas carry only what the model received, so progress must not appear here");
    }

    @Test
    void imageOnlyReturnValueIsCarriedAsDataDelta() {
        // An image return value has no text, so the delta stream carries it as a data delta
        // rather than dropping it from the result.
        List<AgentEvent> events =
                runWithProgressTool(
                        ToolResultBlock.of(
                                ImageBlock.builder()
                                        .source(new URLSource("https://example.com/chart.png"))
                                        .build()));

        List<AgentEvent> dataDeltas =
                events.stream().filter(ToolResultDataDeltaEvent.class::isInstance).toList();
        assertEquals(1, dataDeltas.size(), "the image is emitted as one data delta");
        ToolResultDataDeltaEvent dataDelta = (ToolResultDataDeltaEvent) dataDeltas.get(0);
        assertTrue(dataDelta.getData() instanceof ImageBlock);
    }

    private List<AgentEvent> runWithProgressTool(ToolResultBlock returnValue) {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("c1", "enroll", "alpha")),
                                () -> Flux.just(textResponse("done"))));
        Toolkit tk = new Toolkit();
        tk.registerAgentTool(new ProgressTool("enroll", returnValue));

        List<AgentEvent> events =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("you are helpful")
                        .model(model)
                        .toolkit(tk)
                        .build()
                        .streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("run enroll")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);
        return events;
    }

    /** Streams one progress chunk, then returns {@code returnValue}: the {@code ToolEmitter} deal. */
    private static final class ProgressTool extends ToolBase {
        private final ToolResultBlock returnValue;

        ProgressTool(String name, ToolResultBlock returnValue) {
            super(
                    name,
                    "streams progress then returns",
                    AlwaysAllowTool.schema(),
                    true,
                    true,
                    false,
                    null,
                    false,
                    false);
            this.returnValue = returnValue;
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState ctx) {
            return Mono.just(PermissionDecision.allow("ok"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            param.getEmitter().emit(ToolResultBlock.text("scanning 3 dirs"));
            return Mono.just(returnValue);
        }
    }
}
