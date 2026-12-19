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

import static io.agentscope.core.agent.ProgressiveToolResultTest.tool;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.sop.SopAgent;
import io.agentscope.core.sop.SopInput;
import io.agentscope.core.sop.SopStep;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ReActToolInterruptionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final RuntimeContext context =
            RuntimeContext.builder().userId("u").sessionId("s").build();
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    @SuppressWarnings("removal")
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptAfterSuccessPersistsOnlyTheProcessedResult(boolean journal) {
        var model = ProgressiveToolResultTest.model();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerTool(tool("slow", p -> run("slow")));
        toolkit.registerTool(tool("fast", p -> run("fast")));
        List<String> processed = new CopyOnWriteArrayList<>();
        var host =
                new AgentExecutionHost() {
                    @Override
                    public Mono<ToolResultBlock> normalizeToolResult(
                            RuntimeContext ctx, ToolUseBlock call, ToolResultBlock result) {
                        processed.add(text(result));
                        return Mono.just(
                                ToolResultBlock.success("clean")
                                        .withIdAndName(call.getId(), call.getName()));
                    }

                    @Override
                    public Mono<Void> finish(
                            RuntimeContext ctx, Msg result, Supplier<Mono<Void>> continuation) {
                        return continuation.get();
                    }
                };
        var hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostActingEvent post) {
                            var block = post.getToolResult();
                            processed.add(text(block));
                            post.setToolResult(
                                    ToolResultBlock.success("final")
                                            .withIdAndName(block.getId(), block.getName()));
                        }
                        return Mono.just(event);
                    }
                };
        var interrupt =
                new MiddlewareBase() {
                    @Override
                    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {
                        if (event instanceof ToolResultEndEvent end
                                && "slow-call".equals(end.getToolCallId())) {
                            ((ReActAgent) agent).interrupt(ctx);
                        }
                    }
                };
        var ctx = RuntimeContext.builder(context).put(AgentExecutionHost.class, host).build();
        var builder =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(toolkit)
                        .middleware(interrupt)
                        .hook(hook);
        if (journal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        try (var agent = builder.build()) {
            var result = agent.call(List.of(), ctx).block(TIMEOUT);
            assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
            if (journal) agent.clearStateCache(ctx);
            agent.call(List.of(new UserMessage("continue")), ctx).block(TIMEOUT);
            var saved =
                    model.getLastMessages().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of("slow"), invoked);
            assertEquals(List.of("raw", "clean"), processed);
            assertEquals(
                    List.of("slow-call", "fast-call"),
                    saved.stream().map(ToolResultBlock::getId).toList());
            assertEquals(ToolResultState.SUCCESS, saved.get(0).getState());
            assertEquals("final", text(saved.get(0)));
            assertEquals(ToolResultState.INTERRUPTED, saved.get(1).getState());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptAtStartClosesTheToolEventWithoutExecuting(boolean journal) {
        var toolkit = new Toolkit();
        toolkit.registerTool(tool("slow", p -> run("slow")));
        var model = MockModel.withToolCall("slow", "id", Map.of());
        var builder = ReActAgent.builder().name("reader").model(model).toolkit(toolkit);
        if (journal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        try (var agent = builder.build()) {
            var events =
                    agent.streamEvents(List.of(), context)
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ToolResultStartEvent)
                                            agent.interrupt(context);
                                    })
                            .filter(
                                    event ->
                                            event instanceof ToolResultStartEvent
                                                    || event instanceof ToolResultEndEvent
                                                    || event instanceof AgentResultEvent)
                            .collectList()
                            .block(TIMEOUT);
            assertTrue(invoked.isEmpty());
            assertEquals(3, events.size());
            var start = assertInstanceOf(ToolResultStartEvent.class, events.get(0));
            var end = assertInstanceOf(ToolResultEndEvent.class, events.get(1));
            var result = assertInstanceOf(AgentResultEvent.class, events.get(2));
            assertEquals("id", start.getToolCallId());
            assertEquals(start.getToolCallId(), end.getToolCallId());
            assertEquals(ToolResultState.INTERRUPTED, end.getState());
            assertEquals(GenerateReason.INTERRUPTED, result.getResult().getGenerateReason());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptClosesOnlyUndeliveredExternalRequests(boolean beforeDelivery) {
        var toolkit = new Toolkit();
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("lookup")
                        .description("Read")
                        .parameters(Map.of("type", "object"))
                        .build());
        var interrupt =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        // The step waits for the batch to be saved before delivering the request.
                        return next.apply(input)
                                .doOnNext(
                                        event -> {
                                            if (beforeDelivery
                                                    && event
                                                            instanceof
                                                            RequireExternalExecutionEvent)
                                                ((ReActAgent) agent).interrupt(ctx);
                                        });
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .toolkit(toolkit)
                        .model(MockModel.withToolCall("lookup", "id", Map.of()))
                        .middleware(interrupt)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var state = new SopStepRunState();
            var step = new SopStep("read", "Read", SopAgent.from(agent));
            var events =
                    step.streamEvents(new SopInput.Messages(List.of()), state, context)
                            .doOnNext(
                                    event -> {
                                        if (!beforeDelivery
                                                && event instanceof RequireExternalExecutionEvent)
                                            agent.interrupt(context);
                                    })
                            .filter(
                                    event ->
                                            event instanceof ToolResultStartEvent
                                                    || event instanceof ToolResultEndEvent
                                                    || event
                                                            instanceof
                                                            RequireExternalExecutionEvent)
                            .collectList()
                            .block(TIMEOUT);
            assertEquals(2, events.size());
            var start = assertInstanceOf(ToolResultStartEvent.class, events.get(0));
            var pending = ThreadInteractions.pending(agent.threadJournal(context));
            if (!beforeDelivery) {
                var request = assertInstanceOf(RequireExternalExecutionEvent.class, events.get(1));
                assertEquals(SopPhase.AWAITING, state.getPhase());
                assertEquals(request.getReplyId(), state.getPendingReply().replyId());
                assertTrue(pending.containsKey(start.getToolCallId()));
                return;
            }
            assertEquals(SopPhase.PENDING, state.getPhase());
            assertTrue(pending.isEmpty());
            var end = assertInstanceOf(ToolResultEndEvent.class, events.get(1));
            assertEquals(start.getToolCallId(), end.getToolCallId());
            assertEquals(start.getReplyId(), end.getReplyId());
            assertEquals(ToolResultState.INTERRUPTED, end.getState());
            var saved =
                    agent.getAgentState(context).getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .map(ToolResultBlock::getState)
                            .toList();
            assertEquals(List.of(ToolResultState.INTERRUPTED), saved);
        }
    }

    @Test
    void interruptAtSecondStartDrainsTheFirstDispatchAndAllowsRecovery() {
        // If the first tool enters its body before the interrupt, keep it pending until then.
        var release = Sinks.empty();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(true).build());
        toolkit.registerTool(tool("slow", p -> release.asMono().then(run("slow"))));
        toolkit.registerTool(tool("fast", p -> run("fast")));
        var model = ProgressiveToolResultTest.model();
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(toolkit)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var ends =
                    agent.streamEvents(List.of(), context)
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ToolResultStartEvent start
                                                && "fast-call".equals(start.getToolCallId())) {
                                            agent.interrupt(context);
                                            release.tryEmitEmpty();
                                        }
                                    })
                            .ofType(ToolResultEndEvent.class)
                            .collect(
                                    Collectors.toMap(
                                            ToolResultEndEvent::getToolCallId,
                                            ToolResultEndEvent::getState))
                            .block(TIMEOUT);
            assertTrue(
                    JournalProjection.read(agent.threadJournal(context))
                            .uncertainToolCalls()
                            .isEmpty());
            agent.clearStateCache(context);
            var resumed = agent.call(List.of(new UserMessage("continue")), context).block(TIMEOUT);
            assertEquals("done", resumed.getTextContent());
            assertEquals(ToolResultState.INTERRUPTED, ends.get("fast-call"));
            assertEquals(
                    invoked.isEmpty() ? ToolResultState.ERROR : ToolResultState.SUCCESS,
                    ends.get("slow-call"));
            assertTrue(invoked.isEmpty() || invoked.equals(List.of("slow")));
        }
    }

    private static String text(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private Mono<ToolResultBlock> run(String name) {
        invoked.add(name);
        return Mono.just(ToolResultBlock.success("raw"));
    }
}
