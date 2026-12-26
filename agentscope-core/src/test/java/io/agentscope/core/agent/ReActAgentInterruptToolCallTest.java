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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.config.ReactConfig;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.hook.ErrorEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.interruption.InterruptSource;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.shutdown.AgentShuttingDownException;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tracing.NoopTracer;
import io.agentscope.core.tracing.TracerRegistry;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Tests for {@link ReActAgent#handleInterrupt} reconciling a dangling {@link ToolUseBlock} when an
 * interrupt is signalled between reasoning (tool_use emitted) and acting (tool executed). See
 * issue #2409.
 */
class ReActAgentInterruptToolCallTest {

    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger();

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

    private static ChatResponse toolUseResponse(String toolId, String toolName) {
        Map<String, Object> input = new HashMap<>();
        input.put("query", "x");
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

    /**
     * Interrupts the agent right after the first model call completes, simulating a post-generation
     * resource check (e.g. quota/budget exhaustion): the model has emitted a {@link ToolUseBlock},
     * but the agent is interrupted before acting executes it.
     */
    private static final class InterruptAfterModelCallMiddleware implements MiddlewareBase {
        private final AtomicBoolean fired = new AtomicBoolean();
        private final InterruptSource source;

        InterruptAfterModelCallMiddleware() {
            this(InterruptSource.USER);
        }

        InterruptAfterModelCallMiddleware(InterruptSource source) {
            this.source = source;
        }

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
            return next.apply(input)
                    .concatMap(
                            event -> {
                                if (event instanceof ModelCallEndEvent
                                        && fired.compareAndSet(false, true)) {
                                    if (agent instanceof ReActAgent r) {
                                        if (source == InterruptSource.USER) r.interrupt(ctx);
                                        else r.interrupt(source);
                                    } else {
                                        agent.interrupt();
                                    }
                                }
                                return Flux.just(event);
                            });
        }
    }

    private static ReActAgent buildAgent(ChatModelBase model, MiddlewareBase... middlewares) {
        return ReActAgent.builder()
                .name("asst")
                .model(model)
                .toolkit(new Toolkit())
                .middlewares(List.of(middlewares))
                .build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static ReActAgent.Builder interruptingBuilder(boolean raise) {
        return interruptingBuilder(raise, InterruptSource.USER);
    }

    private static ReActAgent.Builder interruptingBuilder(boolean raise, InterruptSource source) {
        return ReActAgent.builder()
                .name("asst")
                .model(
                        new ScriptedModel(
                                List.of(() -> Flux.just(toolUseResponse("tc1", "search")))))
                .toolkit(new Toolkit())
                .middlewares(List.of(new InterruptAfterModelCallMiddleware(source)))
                .interruptionMessage("Paused")
                .interruptionRaiseCancelledError(raise);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void journalAndHandleAgreeOnCooperativeCancellation(boolean events) {
        assertCooperativeCancellation(events);
    }

    private void assertCooperativeCancellation(boolean events) {
        ReActAgent agent =
                interruptingBuilder(true)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build();
        RuntimeContext context =
                RuntimeContext.builder().userId("u").sessionId("interrupt-journal").build();
        List<Msg> input = List.of(userMsg("search"));
        AgentRun<?> run =
                events ? agent.prepareRun(input, context) : agent.prepareCall(input, context);
        StepVerifier.create(run.stream().then())
                .expectError(CancellationException.class)
                .verify(Duration.ofSeconds(10));
        assertEquals(AgentRun.Status.CANCELLED, run.status());
        assertEquals(
                RunOutcome.Status.CANCELLED, run.outcome().block(Duration.ofSeconds(2)).status());
        assertJournalEnd(agent, context, run, "cancelled");
    }

    private static void assertJournalEnd(
            ReActAgent agent, RuntimeContext context, AgentRun<?> run, String expected) {
        assertEquals(
                List.of(expected),
                agent.threadJournal(context).readAfter(0, 1000).stream()
                        .filter(e -> "run/end".equals(e.type()))
                        .filter(e -> run.runId().equals(e.executionRunId()))
                        .map(e -> e.data().get("status"))
                        .toList());
    }

    @Test
    void defaultInterruptStillCompletesWithInterruptedJournalOutcome() {
        ReActAgent agent =
                interruptingBuilder(false)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build();
        RuntimeContext context = RuntimeContext.builder().userId("u").sessionId("default").build();
        var run = agent.prepareCall(List.of(userMsg("search")), context);
        Msg result = run.stream().single().block(Duration.ofSeconds(10));
        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
        assertEquals(AgentRun.Status.COMPLETED, run.status());
        assertEquals(
                RunOutcome.Status.INTERRUPTED, run.outcome().block(Duration.ofSeconds(2)).status());
        assertJournalEnd(agent, context, run, "interrupted");
    }

    @Test
    void toolInterruptDoesNotBecomeAUserCancellation() {
        ReActAgent agent = interruptingBuilder(true, InterruptSource.TOOL).build();
        var run = agent.prepareCall(List.of(userMsg("search")), null);
        StepVerifier.create(run.stream())
                .assertNext(
                        msg -> assertEquals(GenerateReason.INTERRUPTED, msg.getGenerateReason()))
                .expectComplete()
                .verify(Duration.ofSeconds(10));
        assertEquals(AgentRun.Status.COMPLETED, run.status());
        assertEquals(
                RunOutcome.Status.INTERRUPTED, run.outcome().block(Duration.ofSeconds(2)).status());
    }

    @Test
    void shutdownDoesNotBecomeAUserCancellation() {
        ReActAgent agent = interruptingBuilder(true, InterruptSource.SYSTEM).build();
        var run = agent.prepareCall(List.of(userMsg("search")), null);
        StepVerifier.create(run.stream())
                .expectError(AgentShuttingDownException.class)
                .verify(Duration.ofSeconds(10));
        assertEquals(AgentRun.Status.FAILED, run.status());
    }

    @Test
    void upstreamCancellationIsNotARecoverySignalEvenWhenInterrupted() {
        var ctx = RuntimeContext.builder().userId("u").sessionId("upstream").build();
        var upstream = new CancellationException("upstream");
        var hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreCallEvent pre) {
                            ((ReActAgent) pre.getAgent()).interrupt(ctx);
                            return Mono.error(upstream);
                        }
                        return Mono.just(event);
                    }
                };
        try (var agent =
                interruptingBuilder(true)
                        .hook(hook)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var run = agent.prepareCall(List.of(userMsg("test")), ctx);
            StepVerifier.create(run.stream())
                    .expectErrorMatches(e -> e == upstream)
                    .verify(Duration.ofSeconds(10));
            assertEquals(AgentRun.Status.FAILED, run.status());
            assertEquals(
                    RunOutcome.Status.FAILED, run.outcome().block(Duration.ofSeconds(2)).status());
            assertJournalEnd(agent, ctx, run, "failed");
        }
    }

    @Test
    void copiesInterruptSettingsAndRestoresDefaultText() {
        ReActAgent.Builder builder = interruptingBuilder(true);
        ReActAgent agent = builder.copy().build();
        assertEquals("Paused", agent.getReactConfig().interruptionMessage());
        assertTrue(agent.getReactConfig().interruptionRaiseCancelledError());
        assertEquals(
                agent.getReactConfig(),
                ReActAgent.Builder.fromAgent(agent).build().getReactConfig());
        for (String text : new String[] {null, "", "  "}) {
            assertEquals(
                    ReactConfig.DEFAULT_INTERRUPTION_MESSAGE,
                    builder.copy()
                            .interruptionMessage(text)
                            .build()
                            .getReactConfig()
                            .interruptionMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationTerminatesReplyAndEventHandlesWithoutErrorHook(boolean events) {
        AtomicInteger errors = new AtomicInteger();
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof ErrorEvent) errors.incrementAndGet();
                        return Mono.just(event);
                    }
                };
        AtomicInteger cancellations = new AtomicInteger();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_AGENT);
                    }

                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .doOnError(
                                        CancellationException.class,
                                        e -> cancellations.incrementAndGet());
                    }
                };
        ReActAgent agent = interruptingBuilder(true).hook(hook).middleware(observer).build();
        List<Msg> input = List.of(userMsg("search"));
        AgentRun<?> run = events ? agent.prepareRun(input, null) : agent.prepareCall(input, null);
        StepVerifier.create(run.stream().then())
                .expectError(CancellationException.class)
                .verify(Duration.ofSeconds(5));
        assertEquals(AgentRun.Status.CANCELLED, run.status());
        assertEquals(AgentRun.Status.CANCELLED, run.termination().block(Duration.ofSeconds(1)));
        assertEquals(
                RunOutcome.Status.CANCELLED, run.outcome().block(Duration.ofSeconds(1)).status());
        assertEquals(0, errors.get());
        assertEquals(1, cancellations.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationWaitsForRecoverySaveEvenWhenItFails(boolean fail) throws Exception {
        CompletableFuture<Void> started = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        InMemoryAgentStateStore store =
                new InMemoryAgentStateStore() {
                    @Override
                    public long saveIfVersion(
                            String userId,
                            String sessionId,
                            String key,
                            State value,
                            long version) {
                        started.complete(null);
                        release.orTimeout(5, TimeUnit.SECONDS).join();
                        if (fail) throw new IllegalStateException("save failed");
                        return super.saveIfVersion(userId, sessionId, key, value, version);
                    }
                };
        ReActAgent agent = interruptingBuilder(true).stateStore(store).build();
        AgentRun<Msg> run = agent.prepareCall(List.of(userMsg("search")), null);
        CompletableFuture<Msg> reply = run.stream().single().toFuture();
        try {
            started.get(5, TimeUnit.SECONDS);
            assertEquals(AgentRun.Status.RUNNING, run.status());
            assertFalse(reply.isDone());
        } finally {
            release.complete(null);
        }
        assertThrows(CancellationException.class, () -> reply.get(5, TimeUnit.SECONDS));
    }

    @Test
    void returnsCustomRecoveryMessage() {
        Msg result = interruptingBuilder(false).build().call(List.of(userMsg("search"))).block();
        assertNotNull(result);
        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
        assertEquals("Paused", result.getTextContent());
    }

    @Test
    void propagatesCancellationAfterSavingToolResultAndRecoveryMessage() {
        ReActAgent agent = interruptingBuilder(true).build();
        assertThrows(
                CancellationException.class, () -> agent.call(List.of(userMsg("search"))).block());

        List<Msg> context = agent.getAgentState().getContext();
        Msg recovery = context.get(context.size() - 1);
        assertEquals("Paused", recovery.getTextContent());
        assertEquals(GenerateReason.INTERRUPTED, recovery.getGenerateReason());
        ToolResultBlock result =
                context.get(context.size() - 2).getContentBlocks(ToolResultBlock.class).get(0);
        assertEquals("tc1", result.getId());
        assertEquals(ToolResultState.ERROR, result.getState());
    }

    @Test
    void cancellationDoesNotPoisonTheNextCallBudget() {
        ReActAgent agent =
                interruptingBuilder(true)
                        .maxIters(1)
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () -> Flux.just(toolUseResponse("tc1", "search")),
                                                () -> Flux.just(textResponse("fresh")))))
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build();
        RuntimeContext first = RuntimeContext.builder().userId("u").sessionId("reuse").build();
        RuntimeContext next = RuntimeContext.builder().userId("u").sessionId("reuse").build();
        StepVerifier.create(agent.call(List.of(userMsg("search")), first))
                .expectError(CancellationException.class)
                .verify(Duration.ofSeconds(10));
        Msg value = agent.call(List.of(userMsg("new request")), next).block(Duration.ofSeconds(10));
        assertEquals(GenerateReason.MODEL_STOP, value.getGenerateReason());
        assertEquals("fresh", value.getTextContent());
    }

    @Test
    void interruptAfterToolUseSynthesizesErrorResultAndKeepsContextConsistent() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "search")),
                                () -> Flux.just(textResponse("resumed"))));
        ReActAgent agent = buildAgent(model, new InterruptAfterModelCallMiddleware());

        Msg result = agent.call(List.of(userMsg("do something"))).block();
        assertNotNull(result);
        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());

        List<Msg> context = agent.getAgentState().getContext();
        List<ToolUseBlock> toolUses =
                context.stream()
                        .flatMap(m -> m.getContentBlocks(ToolUseBlock.class).stream())
                        .toList();
        List<ToolResultBlock> toolResults =
                context.stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .toList();

        assertEquals(1, toolUses.size(), "one tool_use should have been emitted");
        assertEquals(
                1,
                toolResults.size(),
                "an error result must be synthesized for the pending tool_use");
        assertEquals(
                toolUses.get(0).getId(),
                toolResults.get(0).getId(),
                "synthesized result must match the pending tool_use id");
        assertEquals(
                ToolResultState.ERROR,
                toolResults.get(0).getState(),
                "synthesized result must be ERROR");

        Msg lastAssistant = null;
        for (int i = context.size() - 1; i >= 0; i--) {
            if (context.get(i).getRole() == MsgRole.ASSISTANT) {
                lastAssistant = context.get(i);
                break;
            }
        }
        assertNotNull(lastAssistant, "a recovery assistant message must exist");
        assertTrue(
                lastAssistant.getContentBlocks(ToolUseBlock.class).isEmpty(),
                "the last assistant message must be the recovery message, not the tool_use");
        assertEquals(GenerateReason.INTERRUPTED, lastAssistant.getGenerateReason());
    }

    @Test
    void resumedRunAfterInterruptRepliesNormally() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "search")),
                                () -> Flux.just(textResponse("resumed-ok"))));
        ReActAgent agent = buildAgent(model, new InterruptAfterModelCallMiddleware());

        Msg first = agent.call(List.of(userMsg("do something"))).block();
        assertNotNull(first);
        assertEquals(GenerateReason.INTERRUPTED, first.getGenerateReason());

        Msg second = agent.call(List.of(userMsg("continue"))).block();
        assertNotNull(second);
        assertEquals("resumed-ok", second.getTextContent());
    }

    /**
     * A user interrupt after the model emits a tool_use must be reconciled (error tool result
     * synthesized) and persisted exactly once via {@link ReActAgent#handleInterrupt}. The
     * call-failure persistence hook must NOT race ahead of that reconciliation and persist an
     * unreconciled dangling tool_use. Regression test for the saveStateAfterCallFailure /
     * InterruptedException interaction.
     */
    @Test
    void interruptPersistsOnceWithReconciledToolResult() {
        ChatModelBase model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.just(toolUseResponse("tc1", "search")),
                                () -> Flux.just(textResponse("resumed"))));
        CountingStateStore store = new CountingStateStore();
        ReActAgent agent =
                buildAgentWithStore(model, store, new InterruptAfterModelCallMiddleware());

        Msg result = agent.call(List.of(userMsg("do something"))).block();
        assertNotNull(result);
        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());

        assertEquals(
                1,
                store.saveIfVersionCalls.get(),
                "interrupt must persist exactly once via handleInterrupt, not preemptively"
                        + " before reconciliation");

        AgentState persisted =
                store.get(
                                null,
                                agent.getDefaultSessionId(),
                                new ThreadKey(null, "asst", "unused-bucket", "main")
                                        .stateEntry("agent_state"),
                                AgentState.class)
                        .orElseThrow();
        List<ToolUseBlock> toolUses =
                persisted.getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolUseBlock.class).stream())
                        .toList();
        List<ToolResultBlock> toolResults =
                persisted.getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .toList();
        assertEquals(1, toolUses.size(), "the emitted tool_use must be persisted");
        assertEquals(
                1,
                toolResults.size(),
                "a matching error tool result must be reconciled for the pending tool_use");
        assertEquals(toolUses.get(0).getId(), toolResults.get(0).getId());
        assertEquals(ToolResultState.ERROR, toolResults.get(0).getState());
    }

    private static ReActAgent buildAgentWithStore(
            ChatModelBase model, InMemoryAgentStateStore store, MiddlewareBase... middlewares) {
        return ReActAgent.builder()
                .name("asst")
                .model(model)
                .toolkit(new Toolkit())
                .middlewares(List.of(middlewares))
                .stateStore(store)
                .build();
    }

    private static final class CountingStateStore extends InMemoryAgentStateStore {
        final AtomicInteger saveIfVersionCalls = new AtomicInteger();

        @Override
        public long saveIfVersion(
                String userId, String sessionId, String key, State value, long expectedVersion) {
            saveIfVersionCalls.incrementAndGet();
            return super.saveIfVersion(userId, sessionId, key, value, expectedVersion);
        }
    }

    @Test
    @SuppressWarnings("removal")
    void tracerWrappingCancellationPreservesDirectCallsAndHandle() {
        var previous = TracerRegistry.get();
        try {
            TracerRegistry.register(
                    new NoopTracer() {
                        @Override
                        public Mono<Msg> callAgent(
                                AgentBase agent, List<Msg> input, Supplier<Mono<Msg>> call) {
                            return call.get()
                                    .onErrorMap(
                                            CancellationException.class, CompletionException::new);
                        }
                    });
            assertCooperativeCancellation(false);
            List<Msg> input = List.of(userMsg("search"));
            try (var agent = interruptingBuilder(true).build()) {
                StepVerifier.create(agent.call(input))
                        .expectError(CancellationException.class)
                        .verify(Duration.ofSeconds(5));
            }
            try (var agent = interruptingBuilder(true).build()) {
                StepVerifier.create(agent.streamEvents(input).then())
                        .expectError(CancellationException.class)
                        .verify(Duration.ofSeconds(5));
            }
        } finally {
            TracerRegistry.register(previous);
        }
    }

    @Test
    void cleanupFailureWithCancellationCauseRemainsAFailure() {
        RunControl control = new RunControl("test");
        var cancellation = new AgentBase.UserCancellation(control.interruption());
        var wrapped = new CompletionException(cancellation);
        assertSame(cancellation, control.userCancellation(wrapped));
        assertFalse(new RunControl("test").isUserCancellation(wrapped));
        control.finishError(new IllegalStateException("cleanup failed", cancellation));
        assertEquals(AgentRun.Status.FAILED, control.status());
    }
}
