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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/** Verifies that compaction fallback does not swallow interrupts or rerun downstream reasoning. */
class CompactionMiddlewareTest {
    @TempDir Path workspace;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overflowDoesNotRestoreNotificationAlreadyRemovedByFinalPreparation(boolean copiedInput) {
        Msg notice =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("old notice")
                        .metadata(
                                Map.of(
                                        Msg.METADATA_SYNTHETIC,
                                        true,
                                        Msg.METADATA_REMINDER_KIND,
                                        "task_delivery"))
                        .build();
        var original = List.of(userMessage("old request"), notice, userMessage("latest"));
        var state = AgentState.builder().context(original).build();
        var ctx = RuntimeContext.builder().agentState(state).build();
        var agent = agent();
        when(agent.journalEnabled()).thenReturn(true);
        when(agent.getModel()).thenReturn(new SuccessfulSummaryModel());
        var recovery = new CompactionMiddleware(null, new SuccessfulSummaryModel(), fixedConfig());
        var calls = new AtomicInteger();
        Msg system = Msg.builder().role(MsgRole.SYSTEM).textContent("Base instructions").build();
        Msg transientState =
                Msg.builder()
                        .textContent("Current runtime state")
                        .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                        .build();
        var request = new java.util.ArrayList<>(List.of(system));
        request.addAll(
                copiedInput
                        ? original.stream()
                                .map(
                                        msg ->
                                                JsonUtils.getJsonCodec()
                                                        .fromJson(
                                                                JsonUtils.getJsonCodec()
                                                                        .toJson(msg),
                                                                Msg.class))
                                .toList()
                        : original);
        request.add(transientState);
        StepVerifier.create(
                        recovery.overflowRecovery()
                                .onReasoning(
                                        agent,
                                        ctx,
                                        new ReasoningInput(request, List.of(), null),
                                        input -> {
                                            if (calls.getAndIncrement() == 0) {
                                                state.contextMutable().clear();
                                                state.contextMutable()
                                                        .addAll(
                                                                List.of(
                                                                        userMessage(
                                                                                "prior summary"
                                                                                        + PAD),
                                                                        userMessage("latest")));
                                                return Flux.error(
                                                        new IllegalStateException(
                                                                "context_length_exceeded"));
                                            }
                                            assertFalse(
                                                    input.messages().stream()
                                                            .anyMatch(
                                                                    msg ->
                                                                            notice.getId()
                                                                                    .equals(
                                                                                            msg
                                                                                                    .getId())));
                                            assertEquals(
                                                    1,
                                                    input.messages().stream()
                                                            .filter(msg -> msg == system)
                                                            .count());
                                            assertEquals(
                                                    1,
                                                    input.messages().stream()
                                                            .filter(msg -> msg == transientState)
                                                            .count());
                                            return Flux.empty();
                                        }))
                .verifyComplete();
        assertEquals(2, calls.get());
        assertFalse(state.contextMutable().contains(transientState));
    }

    @ParameterizedTest
    @ValueSource(strings = {"task_delivery", "empty_response"})
    void nativeOverflowCompactsPersistedNotificationsWithoutDuplicatingThem(String kind) {
        var notice =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("persisted notification")
                        .metadata(
                                Map.of(
                                        Msg.METADATA_SYNTHETIC,
                                        true,
                                        Msg.METADATA_REMINDER_KIND,
                                        kind))
                        .build();
        var calls = new AtomicInteger();
        ChatModelBase execution =
                new ChatModelBase() {
                    public String getModelName() {
                        return "overflow-notice";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() == 0)
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        assertFalse(messages.contains(notice));
                        assertTrue(
                                messages.stream()
                                        .anyMatch(
                                                msg -> {
                                                    Object covered =
                                                            msg.getMetadata()
                                                                    .get(
                                                                            "context.covered_messages");
                                                    return covered instanceof List<?> ids
                                                            && ids.contains(notice.getId());
                                                }));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(TextBlock.builder().text("answer").build()))
                                        .build());
                    }
                };
        var recovery = new CompactionMiddleware(null, new SuccessfulSummaryModel(), fixedConfig());
        var agent =
                ReActAgent.builder()
                        .name("notification-recovery")
                        .model(execution)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .middleware(recovery.overflowRecovery())
                        .build();
        var ctx = context("user", "notice-overflow");
        var run =
                agent.prepareCall(
                        List.of(
                                userMessage("old request" + PAD),
                                notice,
                                userMessage("latest request")),
                        ctx);
        assertEquals("answer", run.stream().blockLast(Duration.ofSeconds(10)).getTextContent());
        assertEquals(2, calls.get());
        assertEquals(AgentRun.Status.COMPLETED, run.status());
    }

    @Test
    void nativeOverflowRecoveryKeepsOneExecutionAndRecordsBothModelCalls() {
        AtomicInteger calls = new AtomicInteger();
        ChatModelBase model =
                new ChatModelBase() {
                    public String getModelName() {
                        return "overflow-once";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() == 0)
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(TextBlock.builder().text("answer").build()))
                                        .build());
                    }
                };
        var recovery = new CompactionMiddleware(null, new SuccessfulSummaryModel(), fixedConfig());
        var agent =
                ReActAgent.builder()
                        .name("overflow-test")
                        .model(model)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .middleware(recovery.overflowRecovery())
                        .build();
        var ctx = context("user", "overflow-session");
        var run =
                agent.prepareCall(
                        List.of(userMessage("old context" + PAD), userMessage("latest request")),
                        ctx);
        assertEquals("answer", run.stream().blockLast(Duration.ofSeconds(10)).getTextContent());
        assertEquals(AgentRun.Status.COMPLETED, run.status());
        assertEquals(2, calls.get());
        var facts = agent.threadJournal(ctx).readAfter(0, 1000);
        assertEquals(1, facts.stream().filter(e -> e.type().equals("run/start")).count());
        assertEquals(1, facts.stream().filter(e -> e.type().equals("run/end")).count());
        assertTrue(facts.stream().allMatch(e -> run.runId().equals(e.executionRunId())));
        assertTrue(facts.stream().filter(e -> e.type().equals("model/end")).count() >= 2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overflowRecoveryExcludesSyntheticOptOutFromSummaryModel(boolean journalEnabled) {
        Msg excluded =
                userMessage("private temporary material" + PAD)
                        .withMetadata(
                                Map.of(
                                        Msg.METADATA_SYNTHETIC,
                                        true,
                                        ConversationCompactor.EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY,
                                        true));
        var reasoningCalls = new AtomicInteger();
        var prompts = new ArrayList<String>();
        ChatModelBase reasoningModel =
                new ChatModelBase() {
                    public String getModelName() {
                        return "overflow-once";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (reasoningCalls.getAndIncrement() == 0) {
                            assertTrue(messages.contains(excluded));
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(TextBlock.builder().text("answer").build()))
                                        .build());
                    }
                };
        ChatModelBase summaryModel =
                new ChatModelBase() {
                    public String getModelName() {
                        return "recording-summary";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        prompts.add(messages.get(0).getTextContent());
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("summary")
                                                                .build()))
                                        .build());
                    }
                };
        var recovery = new CompactionMiddleware(null, summaryModel, fixedConfig());
        var builder =
                ReActAgent.builder()
                        .name("overflow-opt-out")
                        .model(reasoningModel)
                        .middleware(recovery.overflowRecovery());
        if (journalEnabled) {
            builder.threadJournalStore(new InMemoryThreadJournalStore());
        } else {
            builder.journalEnabled(false);
        }
        try (var agent = builder.build()) {
            var run =
                    agent.prepareCall(
                            List.of(
                                    userMessage("previous genuine request" + PAD),
                                    excluded,
                                    userMessage("latest request")),
                            context("user", "overflow-opt-out"));
            assertEquals("answer", run.stream().blockLast(Duration.ofSeconds(10)).getTextContent());
        }
        assertEquals(2, reasoningCalls.get());
        assertEquals(1, prompts.size());
        assertTrue(prompts.get(0).contains("previous genuine request"));
        assertFalse(prompts.get(0).contains("private temporary material"));
    }

    /** An ordinary compaction failure skips compaction and invokes original reasoning once. */
    @Test
    void ordinaryCompactionFailureFallsBackToOriginalInputOnce() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new SynchronousFailingSummaryModel(
                                new IllegalStateException("summary provider unavailable")),
                        fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.empty();
                                }))
                .verifyComplete();

        assertEquals(1, nextCalls.get());
    }

    /** A failed summary must not replace history with a failure placeholder. */
    @Test
    void ordinarySummaryFailurePreservesOriginalInput() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new FailingSummaryModel(
                                new IllegalStateException("summary provider unavailable")),
                        fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    assertEquals(input().messages().size(), next.messages().size());
                                    assertEquals(
                                            input().messages().get(0).getTextContent(),
                                            next.messages().get(0).getTextContent());
                                    return Flux.empty();
                                }))
                .verifyComplete();

        assertEquals(1, nextCalls.get());
    }

    /** An interrupt during real compaction summarization must propagate without entering reasoning. */
    @Test
    void interruptedSummaryCompactionPropagatesWithoutCallingNext() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new FailingSummaryModel(
                                new InterruptedException("interrupted while compacting")),
                        fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.empty();
                                }))
                .expectError(InterruptedException.class)
                .verify();

        assertEquals(0, nextCalls.get());
    }

    /** An async interrupt from real compaction summarization must not degrade to reasoning. */
    @Test
    void asynchronousInterruptedSummaryCompactionPropagatesWithoutCallingNext() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new AsyncFailingSummaryModel(
                                new InterruptedException("interrupted while compacting")),
                        fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.empty();
                                }))
                .expectError(InterruptedException.class)
                .verify();

        assertEquals(0, nextCalls.get());
    }

    /** A user interrupt wrapped by Reactor or application exceptions must also propagate. */
    @Test
    void wrappedInterruptedCompactionPropagatesWithoutCallingNext() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new FailingSummaryModel(
                                new IllegalStateException(
                                        "compaction wrapper",
                                        new InterruptedException("interrupted while compacting"))),
                        fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.empty();
                                }))
                .expectErrorMatches(
                        error ->
                                error instanceof IllegalStateException
                                        && error.getCause() instanceof InterruptedException)
                .verify();

        assertEquals(0, nextCalls.get());
    }

    /** A cyclic exception cause chain must terminate and retain ordinary compaction fallback. */
    @Test
    void cyclicCompactionFailureCauseFallsBackWithoutLooping() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null, new FailingSummaryModel(new CyclicCauseException()), fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.empty();
                                }))
                .verifyComplete();

        assertEquals(1, nextCalls.get());
    }

    /** An interrupt from downstream reasoning must propagate without a fallback retry. */
    @Test
    void interruptedDownstreamPropagatesWithoutRetryingNext() {
        AtomicInteger nextCalls = new AtomicInteger();
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), fixedConfig());

        StepVerifier.create(
                        middleware.onReasoning(
                                agent(),
                                context("user", "session"),
                                input(),
                                next -> {
                                    nextCalls.incrementAndGet();
                                    return Flux.error(
                                            new InterruptedException(
                                                    "interrupted while reasoning"));
                                }))
                .expectError(InterruptedException.class)
                .verify();

        assertEquals(1, nextCalls.get());
    }

    /** An interrupted concurrent session must not prevent another session from entering reasoning. */
    @Test
    void concurrentSessionInterruptDoesNotAffectOtherSession() {
        AtomicInteger interruptedNextCalls = new AtomicInteger();
        AtomicInteger activeNextCalls = new AtomicInteger();
        Set<String> compactedSessions = ConcurrentHashMap.newKeySet();
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null, new PerSessionSummaryModel(compactedSessions), fixedConfig());

        Flux<AgentEvent> interrupted =
                middleware.onReasoning(
                        agent(),
                        context("user-a", "session-a"),
                        input("session-a previous", "session-a latest"),
                        next -> {
                            interruptedNextCalls.incrementAndGet();
                            return Flux.empty();
                        });
        Flux<AgentEvent> active =
                middleware.onReasoning(
                        agent(),
                        context("user-b", "session-b"),
                        input("session-b previous", "session-b latest"),
                        next -> {
                            activeNextCalls.incrementAndGet();
                            return Flux.empty();
                        });

        Flux.mergeDelayError(
                        2,
                        interrupted.materialize().subscribeOn(Schedulers.parallel()),
                        active.materialize().subscribeOn(Schedulers.parallel()))
                .collectList()
                .block();

        assertEquals(Set.of("session-a", "session-b"), compactedSessions);
        assertEquals(0, interruptedNextCalls.get());
        assertEquals(1, activeNextCalls.get());
        assertTrue(compactedSessions.contains("session-b"));
    }

    /** An interrupt in a regular model stream must make one request and end as INTERRUPTED. */
    @Test
    void modelStreamInterruptProducesOneCallAndInterruptedTerminalReason() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        CountingDelayedFirstChunkModel model = new CountingDelayedFirstChunkModel(subscribed);
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, model, noCompactionConfig());
        ReActAgent agent =
                ReActAgent.builder()
                        .name("compaction-test-agent")
                        .sysPrompt("test")
                        .model(model)
                        .middleware(middleware)
                        .build();
        RuntimeContext context = context("user", "session");

        var reply =
                agent.call(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("test")
                                                .build()),
                                context)
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        assertTrue(subscribed.await(5, TimeUnit.SECONDS), "model stream should start");
        agent.interrupt(context);

        assertEquals(
                GenerateReason.INTERRUPTED, reply.get(5, TimeUnit.SECONDS).getGenerateReason());
        assertEquals(1, model.callCount.get());
    }

    /** Interrupting one concurrent user session must not cancel the other session's model stream. */
    @Test
    void interruptingOneSessionDoesNotCancelConcurrentSession() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(2);
        CountingDelayedFirstChunkModel model = new CountingDelayedFirstChunkModel(subscribed);
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, model, noCompactionConfig());
        ReActAgent agent =
                ReActAgent.builder()
                        .name("compaction-test-agent")
                        .sysPrompt("test")
                        .model(model)
                        .middleware(middleware)
                        .build();
        RuntimeContext interruptedContext = context("user-a", "session-a");
        RuntimeContext activeContext = context("user-b", "session-b");

        var interruptedReply =
                agent.call(List.of(userMessage("interrupt me")), interruptedContext)
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        var activeReply =
                agent.call(List.of(userMessage("finish normally")), activeContext)
                        .subscribeOn(Schedulers.parallel())
                        .toFuture();
        assertTrue(subscribed.await(5, TimeUnit.SECONDS), "both model streams should start");
        agent.interrupt(interruptedContext);

        assertEquals(
                GenerateReason.INTERRUPTED,
                interruptedReply.get(5, TimeUnit.SECONDS).getGenerateReason());
        assertFalse(
                activeReply.get(5, TimeUnit.SECONDS).getGenerateReason()
                        == GenerateReason.INTERRUPTED);
        assertEquals(2, model.callCount.get());
    }

    /**
     * Without a dedicated config model, the per-call model of the executing agent (its {@code
     * RuntimeContext}) drives compaction; the build-time field model must not serve it.
     */
    /**
     * End to end through {@link HarnessAgent#streamEvents}: a proactive compaction raised inside
     * final request preparation reaches the subscriber as started / finished custom events, in
     * that order and before the reasoning reply, without the application wiring any observer.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void proactiveCompactionReachesStreamEventsSubscriber(boolean withJournal) {
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        ChatModelBase model = summaryThenReplyModel(events);
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("compaction-events")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .compaction(
                                CompactionConfig.builder()
                                        .triggerMessages(2)
                                        .keepMessages(1)
                                        .flushBeforeCompact(false)
                                        .build());
        if (withJournal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        try (HarnessAgent agent = builder.build()) {
            var ctx = context("user", withJournal ? "journaled" : "plain");
            for (String text : List.of("first " + PAD, "second", "third")) {
                agent.streamEvents(userMessage(text), ctx)
                        .doOnNext(events::add)
                        .blockLast(Duration.ofSeconds(10));
            }
        }

        List<String> lifecycle =
                events.stream()
                        .filter(
                                e ->
                                        e instanceof CustomEvent custom
                                                && custom.getName()
                                                        .startsWith("context_compaction_"))
                        .map(e -> ((CustomEvent) e).getName())
                        .toList();
        // Three turns at triggerMessages(2): the second and third each compact once. Every
        // started must be immediately followed by its finished.
        assertFalse(lifecycle.isEmpty());
        for (int i = 0; i < lifecycle.size(); i += 2) {
            assertEquals(
                    List.of(
                            ConversationCompactor.COMPACTION_STARTED_EVENT,
                            ConversationCompactor.COMPACTION_FINISHED_EVENT),
                    lifecycle.subList(i, Math.min(i + 2, lifecycle.size())));
        }
        CustomEvent finished =
                (CustomEvent)
                        events.stream()
                                .filter(
                                        e ->
                                                e instanceof CustomEvent custom
                                                        && ConversationCompactor
                                                                .COMPACTION_FINISHED_EVENT
                                                                .equals(custom.getName()))
                                .findFirst()
                                .orElseThrow();
        assertEquals("completed", finished.getValue().get("status"));
        assertTrue(
                ((Number) finished.getValue().get("afterMsgCount")).intValue() > 0
                        && ((Number) finished.getValue().get("afterTokenCount")).longValue() > 0,
                "a completed compaction reports the metrics of the messages it produced");
        // Each compaction runs inside request preparation: its finished event precedes the
        // model call of the reasoning step it prepared.
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof CustomEvent custom
                    && ConversationCompactor.COMPACTION_FINISHED_EVENT.equals(custom.getName())) {
                assertTrue(
                        events.subList(i + 1, events.size()).stream()
                                .anyMatch(ModelCallStartEvent.class::isInstance),
                        "a model call must follow the finished event");
            }
        }
    }

    /**
     * Emergency compaction after a provider overflow reports the same lifecycle as a proactive
     * one, so a UI can explain the retry instead of showing an unexplained second model call.
     */
    @Test
    void overflowRecoveryCompactionReachesStreamEventsSubscriber() {
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger overflowed = new AtomicInteger();
        ChatModelBase model =
                new ChatModelBase() {
                    public String getModelName() {
                        return "overflow-once-events";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        boolean summary = isSummaryRequest(messages);
                        // The first reasoning call overflows; flush and summary calls never do.
                        if (!summary && overflowed.compareAndSet(0, 1)) {
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text(
                                                                        summary
                                                                                ? "SUMMARY"
                                                                                : "answer")
                                                                .build()))
                                        .build());
                    }
                };
        var recovery =
                new CompactionMiddleware(
                                null,
                                null,
                                CompactionConfig.builder()
                                        .triggerMessages(Integer.MAX_VALUE)
                                        .triggerTokens(Integer.MAX_VALUE)
                                        .build())
                        .overflowRecovery();
        ReActAgent agent =
                ReActAgent.builder()
                        .name("overflow-compaction-events")
                        .model(model)
                        .middleware(recovery)
                        .build();
        var ctx = context("user", "overflow-events");
        // Sent as input so the agent owns the state; the recovery compacts the padded prefix
        // and keeps the latest user message as the tail.
        List<Msg> history = List.of(userMessage("old " + PAD), userMessage("latest"));

        agent.streamEvents(history, ctx).doOnNext(events::add).blockLast(Duration.ofSeconds(10));
        assertEquals(1, overflowed.get());
        assertEquals(
                "answer",
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(e -> ((AgentResultEvent) e).getResult().getTextContent())
                        .findFirst()
                        .orElseThrow());

        List<String> lifecycle =
                events.stream()
                        .filter(
                                e ->
                                        e instanceof CustomEvent custom
                                                && custom.getName()
                                                        .startsWith("context_compaction_"))
                        .map(e -> ((CustomEvent) e).getName())
                        .toList();
        assertEquals(
                List.of(
                        ConversationCompactor.COMPACTION_STARTED_EVENT,
                        ConversationCompactor.COMPACTION_FINISHED_EVENT),
                lifecycle);
        assertEquals(
                "completed",
                events.stream()
                        .filter(
                                e ->
                                        e instanceof CustomEvent custom
                                                && ConversationCompactor.COMPACTION_FINISHED_EVENT
                                                        .equals(custom.getName()))
                        .map(e -> ((CustomEvent) e).getValue().get("status"))
                        .findFirst()
                        .orElseThrow());
    }

    /** Serves a summary when the request is the compaction prompt, a short reply otherwise. */
    private ChatModelBase summaryThenReplyModel(List<AgentEvent> events) {
        return new ChatModelBase() {
            public String getModelName() {
                return "summary-then-reply";
            }

            protected Flux<ChatResponse> doStream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boolean summary = isSummaryRequest(messages);
                if (summary) {
                    // The subscriber must already know the compaction started.
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof CustomEvent custom
                                                            && ConversationCompactor
                                                                    .COMPACTION_STARTED_EVENT
                                                                    .equals(custom.getName())),
                            "started event must precede the summary model call");
                }
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text(summary ? "SUMMARY" : "reply")
                                                        .build()))
                                .build());
            }
        };
    }

    /** The standard summary prompt is the only request that carries its role header. */
    private static boolean isSummaryRequest(List<Msg> messages) {
        return messages.stream()
                .anyMatch(
                        msg ->
                                msg.getTextContent() != null
                                        && msg.getTextContent()
                                                .contains("Context Extraction Assistant"));
    }

    @Test
    void perCallModelDrivesCompactionWhenNoDedicatedModel() {
        ChatModelBase perCall =
                new ChatModelBase() {
                    public String getModelName() {
                        return "per-call";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("per-call-compacted")
                                                                .build()))
                                        .build());
                    }
                };
        ChatModelBase defaultModel =
                new ChatModelBase() {
                    public String getModelName() {
                        return "default";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("default-model-compacted")
                                                                .build()))
                                        .build());
                    }
                };
        ReActAgent agent = mock(ReActAgent.class);
        when(agent.getName()).thenReturn("compaction-test-agent");
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(perCall);
        when(agent.getModel()).thenReturn(defaultModel);
        // No dedicated compaction model: the field is null, so compaction resolves the
        // agent's per-call (context-pinned) model instead of its default.
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, fixedConfig());

        List<Msg> downstream = new ArrayList<>();
        StepVerifier.create(
                        middleware.onReasoning(
                                agent,
                                context("user", "session"),
                                input("previous context" + PAD, "latest request"),
                                next -> {
                                    downstream.addAll(next.messages());
                                    return Flux.empty();
                                }))
                .verifyComplete();

        String rendered =
                downstream.stream()
                        .map(Msg::getTextContent)
                        .collect(java.util.stream.Collectors.joining(" "));
        assertTrue(
                rendered.contains("per-call-compacted"),
                () -> "expected per-call summary: " + rendered);
        assertFalse(
                rendered.contains("default-model-compacted"),
                () -> "default model must not compact: " + rendered);
    }

    @Test
    void pruneSkipsToolsThatDeclareNonPrunable() {
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerTokens(3_000)
                        .prune(
                                CompactionConfig.PruneConfig.builder()
                                        .protectTokens(0)
                                        .minimumTokens(1)
                                        .maxOutputChars(10)
                                        .build())
                        .build();
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, config);
        String bulky = "x".repeat(2_000);
        List<Msg> history =
                List.of(
                        toolResultMessage("call-1", "execute", bulky),
                        toolResultMessage("call-2", "read_file", bulky),
                        userMessage("hi"));
        ModelCallInput input = new ModelCallInput(history, List.of(), null, mock(Model.class));

        CompactionMiddleware.Candidate candidate =
                middleware
                        .prepareCandidate(
                                pruneDeclaringAgent(),
                                RuntimeContext.empty(),
                                input,
                                100_000,
                                history,
                                CompactionMiddlewareTest::textVolume,
                                message -> textVolume(List.of(message)))
                        .block();

        assertNotNull(candidate);
        List<Msg> result = candidate.history();
        // execute is undeclared: its old result is trimmed to a head+tail preview.
        assertTrue(
                resultText(result.get(0)).contains("chars pruned"),
                () -> "undeclared tool must be pruned: " + resultText(result.get(0)));
        // read_file declares prunable=false on the toolkit: its result survives verbatim.
        assertEquals(bulky, resultText(result.get(1)));
        assertEquals(history.get(2), result.get(2));
    }

    private static Msg toolResultMessage(String id, String name, String text) {
        return Msg.builder()
                .role(MsgRole.TOOL)
                .content(ToolResultBlock.of(id, name, TextBlock.builder().text(text).build()))
                .build();
    }

    private static String resultText(Msg message) {
        ToolResultBlock result = message.getContentBlocks(ToolResultBlock.class).get(0);
        StringBuilder output = new StringBuilder();
        for (ContentBlock block : result.getOutput()) {
            if (block instanceof TextBlock t && t.getText() != null) {
                output.append(t.getText());
            }
        }
        return output.toString();
    }

    private static long textVolume(List<Msg> messages) {
        return messages.stream().mapToLong(CompactionMiddlewareTest::textVolumeOf).sum();
    }

    private static long textVolumeOf(Msg message) {
        long total = 0;
        for (ContentBlock block : message.getContent()) {
            if (block instanceof TextBlock t && t.getText() != null) {
                total += t.getText().length();
            }
        }
        for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
            for (ContentBlock block : result.getOutput()) {
                if (block instanceof TextBlock t && t.getText() != null) {
                    total += t.getText().length();
                }
            }
        }
        return total;
    }

    private static Agent pruneDeclaringAgent() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new DeclaredNonPrunableTools());
        return new AgentBase("prune-agent") {
            @Override
            public Toolkit getToolkit() {
                return toolkit;
            }

            @Override
            protected Mono<Msg> doCall(List<Msg> msgs) {
                return Mono.empty();
            }

            @Override
            protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... originalArgs) {
                return Mono.empty();
            }
        };
    }

    static final class DeclaredNonPrunableTools {
        @Tool(name = "read_file", description = "Read a file", prunable = false)
        public String readFile(@ToolParam(name = "path", description = "File path") String path) {
            return path;
        }
    }

    @Test
    void nonPrunableToolNamesReadsDeclarationsFromToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new PruneDeclarationTools());

        Set<String> names = CompactionMiddleware.nonPrunableToolNames(toolkit);

        assertTrue(names.contains("protected_output"));
        assertFalse(names.contains("ordinary_output"));
    }

    static final class PruneDeclarationTools {
        @Tool(name = "protected_output", description = "Protected output", prunable = false)
        public String protectedOutput() {
            return "protected";
        }

        @Tool(name = "ordinary_output", description = "Ordinary output")
        public String ordinaryOutput() {
            return "ordinary";
        }
    }

    /** Creates stable configuration that enters the compaction branch. */
    private CompactionConfig fixedConfig() {
        return CompactionConfig.builder()
                .triggerTokens(1)
                .keepTokens(1)
                .flushBeforeCompact(false)
                .prune(null)
                .build();
    }

    /** Padding that keeps recovery fixtures larger than the fixed summary-wrapper cost. */
    private static final String PAD = " earlier conversation detail".repeat(40);

    /** Creates stable configuration that bypasses compaction for model-stream interrupt tests. */
    private CompactionConfig noCompactionConfig() {
        return CompactionConfig.builder()
                .triggerMessages(0)
                .triggerTokens(Integer.MAX_VALUE)
                .keepTokens(0)
                .build();
    }

    /** Creates the ReActAgent test double required by the middleware. */
    private ReActAgent agent() {
        ReActAgent agent = mock(ReActAgent.class);
        when(agent.getName()).thenReturn("compaction-test-agent");
        return agent;
    }

    /** Creates a runtime context isolated by user and session. */
    private RuntimeContext context(String userId, String sessionId) {
        return RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
    }

    /** Creates the minimal input containing one user message. */
    private ReasoningInput input() {
        return input("previous context", "latest request");
    }

    /** Creates input with enough conversation messages for compaction to cut a prefix. */
    private ReasoningInput input(String first, String second) {
        return new ReasoningInput(
                List.of(userMessage(first), userMessage(second)), List.of(), null);
    }

    /** Creates a minimal user message shared by single-session and concurrent-session tests. */
    private Msg userMessage(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    /** Throws while creating the summary publisher, exercising the outer compaction fallback. */
    private static final class SynchronousFailingSummaryModel extends ChatModelBase {
        private final RuntimeException error;

        private SynchronousFailingSummaryModel(RuntimeException error) {
            this.error = error;
        }

        @Override
        public String getModelName() {
            return "synchronous-failing-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            throw error;
        }
    }

    /** Provides a summary model that emits one successful summary chunk. */
    private static final class SuccessfulSummaryModel extends ChatModelBase {

        @Override
        public String getModelName() {
            return "successful-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("summary").build()))
                            .build());
        }
    }

    /** Provides a real summary-model failure for compaction boundary tests. */
    private static class FailingSummaryModel extends ChatModelBase {
        private final Throwable error;

        private FailingSummaryModel(Throwable error) {
            this.error = error;
        }

        @Override
        public String getModelName() {
            return "failing-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.error(error);
        }
    }

    /** Provides an asynchronous summary-model failure for in-flight interrupt coverage. */
    private static final class AsyncFailingSummaryModel extends FailingSummaryModel {

        private AsyncFailingSummaryModel(Throwable error) {
            super(error);
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return super.doStream(messages, tools, options)
                    .delaySubscription(Duration.ofMillis(20));
        }
    }

    /** Fails one session's summary while allowing another to complete. */
    private static final class PerSessionSummaryModel extends ChatModelBase {
        private final Set<String> compactedSessions;

        private PerSessionSummaryModel(Set<String> compactedSessions) {
            this.compactedSessions = compactedSessions;
        }

        @Override
        public String getModelName() {
            return "per-session-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            String rendered = messages.get(0).getTextContent();
            if (rendered.contains("session-a")) {
                compactedSessions.add("session-a");
                return Flux.error(new InterruptedException("interrupted session-a"));
            }
            compactedSessions.add("session-b");
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("summary").build()))
                            .build());
        }
    }

    /** Provides a model interruptible before its first chunk to verify real ReAct stream request counts. */
    private static final class CountingDelayedFirstChunkModel extends ChatModelBase {
        private final CountDownLatch subscribed;
        private final AtomicInteger callCount = new AtomicInteger();

        private CountingDelayedFirstChunkModel(CountDownLatch subscribed) {
            this.subscribed = subscribed;
        }

        @Override
        public String getModelName() {
            return "counting-delayed-first-chunk";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.defer(
                    () -> {
                        callCount.incrementAndGet();
                        subscribed.countDown();
                        return Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("reply")
                                                                        .build()))
                                                .build())
                                .delaySubscription(Duration.ofMillis(200));
                    });
        }
    }

    /** Supplies a malformed cause chain to verify cycle-safe interruption detection. */
    private static final class CyclicCauseException extends RuntimeException {

        @Override
        public synchronized Throwable getCause() {
            return this;
        }
    }
}
