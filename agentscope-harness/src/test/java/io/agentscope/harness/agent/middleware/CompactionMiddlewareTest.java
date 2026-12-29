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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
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
import io.agentscope.harness.agent.context.ContextBudgetExceededException;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextSelectionPolicy;
import io.agentscope.harness.agent.context.ContextSources;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.LearnedContextWindows;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactionStrategy;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/** Verifies that compaction fallback does not swallow interrupts or rerun downstream reasoning. */
class CompactionMiddlewareTest {
    @Test
    void decimalRatiosFloorOnlyFractionalTokens() {
        var config = CompactionConfig.builder().triggerRatio(0.58).keepTokensRatio(0.29).build();
        var resolved = config.resolveForRequestBudget(100, 100, 0);
        assertEquals(58, resolved.getTriggerTokens());
        assertEquals(29, resolved.getKeepTokens());
        assertEquals(56, config.resolveForRequestBudget(100, 101, 2).getTriggerTokens());
    }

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overflowOffloadsImagesAndTruncatesOnlyWhenOriginalContentIsReadable(boolean stale) {
        var store = new InMemoryThreadJournalStore();
        var image = DataBlock.builder().source(new Base64Source("image/png", "AQ==")).build();
        var old = userMessage("initial");
        var revised =
                old.withContent(List.of(TextBlock.builder().text("revised" + PAD).build(), image));
        var latest = userMessage("latest").withContent(List.of(image));
        var history = List.of(revised, latest);
        var state = AgentState.builder().context(history).build();
        var rc =
                RuntimeContext.builder()
                        .userId("user")
                        .sessionId("session")
                        .agentState(state)
                        .build();
        var key = new ThreadKey("user", "compaction-test-agent", "session", "main");
        var journal = store.open(key, rc);
        var recorder = new InvocationRecorder(journal, "turn");
        try {
            rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
            if (stale) {
                recorder.checkpoint(
                                AgentState.builder().context(List.of(old, latest)).build(), "first")
                        .block();
            }
            recorder.checkpoint(state, "current").block();
            var model = mock(Model.class);
            when(model.getModelName()).thenReturn("summary");
            when(model.stream(any(), any(), any()))
                    .thenReturn(Flux.just(ChatResponse.builder().finishReason("length").build()));
            var agent = agent();
            when(agent.getModel(rc)).thenReturn(model);
            when(agent.threadKey(rc)).thenReturn(key);
            var cfg = CompactionConfig.builder().maxImages(1).flushBeforeCompact(false).build();
            var filesystem = mock(AbstractFilesystem.class);
            when(filesystem.uploadFiles(any(), any()))
                    .thenReturn(List.of(FileUploadResponse.success("saved")));
            var recovery =
                    new CompactionMiddleware(
                            null, model, cfg, null, false, null, filesystem, store, null);
            var attempts = new AtomicInteger();
            StepVerifier.create(
                            recovery.overflowRecovery()
                                    .onReasoning(
                                            agent,
                                            rc,
                                            new ReasoningInput(history, List.of(), null),
                                            input -> {
                                                if (attempts.getAndIncrement() == 0)
                                                    return Flux.error(
                                                            new IllegalStateException(
                                                                    "context_length_exceeded"));
                                                assertEquals(2, input.messages().size());
                                                assertSame(latest, input.messages().get(1));
                                                var first = input.messages().get(0);
                                                if (stale) {
                                                    assertEquals(
                                                            old,
                                                            ThreadHistory.transcript(journal)
                                                                    .messages()
                                                                    .get(0));
                                                    assertTrue(
                                                            first.getTextContent()
                                                                    .contains("revised"));
                                                    assertFalse(
                                                            first.hasContentBlocks(
                                                                    DataBlock.class));
                                                } else {
                                                    assertEquals(
                                                            revised,
                                                            ThreadHistory.transcript(journal)
                                                                    .messages()
                                                                    .get(0));
                                                    assertTrue(
                                                            first.getTextContent()
                                                                    .contains("thread_history("));
                                                }
                                                return Flux.empty();
                                            }))
                    .verifyComplete();
            assertEquals(2, attempts.get());
            org.mockito.Mockito.verify(filesystem).uploadFiles(any(), any());
        } finally {
            recorder.close();
        }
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

    @Test
    void defaultsUseProportionalWatermarkAndTailWithoutEagerPruning() {
        CompactionConfig defaults = CompactionConfig.builder().build();
        assertNull(defaults.getPruneConfig());
        assertEquals(0, defaults.getTriggerMessages());
        assertEquals(0, defaults.getTriggerTokens());
        assertEquals(0.80, defaults.getTriggerRatio());
        assertEquals(0.10, defaults.getKeepTokensRatio());
        assertEquals(100, defaults.resolveForConversationBudget(1_000).getKeepTokens());
        assertEquals(100_000, defaults.resolveForConversationBudget(1_000_000).getKeepTokens());
        assertEquals(
                128_000,
                defaults.resolveForConversationBudget(defaults.standaloneBudget(0))
                        .getTriggerTokens());
        assertEquals(
                8_000,
                CompactionConfig.builder()
                        .keepTokensMax(8_000)
                        .build()
                        .resolveForConversationBudget(1_000_000)
                        .getKeepTokens());
    }

    @Test
    void triggerRatioRejectsNonPositiveOverOneAndNonFiniteValues() {
        for (double invalid :
                new double[] {
                    0.0, -0.1, 1.01, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
                }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> CompactionConfig.builder().triggerRatio(invalid),
                    () -> "Expected rejection for triggerRatio=" + invalid);
        }
        assertEquals(0.80, CompactionConfig.builder().triggerRatio(0.80).build().getTriggerRatio());
        assertEquals(1.0, CompactionConfig.builder().triggerRatio(1.0).build().getTriggerRatio());
    }

    @Test
    void effectiveConfigCopiesPreserveTriggerRatio() {
        CompactionConfig base =
                CompactionConfig.builder()
                        .triggerRatio(0.80)
                        .prune(CompactionConfig.PruneConfig.defaults())
                        .build();
        assertEquals(0.80, base.withEffective(800, 200).getTriggerRatio());
        assertEquals(0.80, base.withPruneExclusions(Set.of("read_file")).getTriggerRatio());
    }

    @Test
    void prepareCandidateAndStandaloneReasoningScaleBudgetByTriggerRatio() {
        CompactionConfig ratio85 =
                CompactionConfig.builder()
                        .triggerRatio(0.85)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .build();
        CompactionConfig ratio80 =
                CompactionConfig.builder()
                        .triggerRatio(0.80)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .build();

        List<Msg> below85 = List.of(userMessage("a".repeat(800)), userMessage("b".repeat(40)));
        List<Msg> at85 = List.of(userMessage("a".repeat(800)), userMessage("b".repeat(50)));

        CompactionMiddleware mw85 =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), ratio85);
        CompactionMiddleware.Candidate cBelow =
                mw85.prepareCandidate(
                                agent(),
                                RuntimeContext.empty(),
                                new ModelCallInput(below85, List.of(), null, mock(Model.class)),
                                1_000,
                                below85,
                                CompactionMiddlewareTest::textVolume,
                                m -> textVolume(List.of(m)))
                        .block();
        assertNotNull(cBelow);
        assertEquals(below85, cBelow.history());

        CompactionMiddleware.Candidate cAt =
                mw85.prepareCandidate(
                                agent(),
                                RuntimeContext.empty(),
                                new ModelCallInput(at85, List.of(), null, mock(Model.class)),
                                1_000,
                                at85,
                                CompactionMiddlewareTest::textVolume,
                                m -> textVolume(List.of(m)))
                        .block();
        assertNotNull(cAt);
        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, cAt.history().get(0).getName());

        // Standalone onReasoning path: window=25_000, reserved=20_000 => budget=5_000 => 80%=4_000
        Model standaloneModel = mock(Model.class);
        when(standaloneModel.getModelName()).thenReturn("standalone");
        when(standaloneModel.getContextWindowSize()).thenReturn(25_000);
        when(standaloneModel.stream(any(), any(), any()))
                .thenReturn(
                        Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("summary")
                                                                .build()))
                                        .build()));
        ReActAgent reactAgent = agent();
        when(reactAgent.getModel(any())).thenReturn(standaloneModel);
        // ContextTokenEstimator.approximate() counts ~2.5 chars/token, so 11_000 chars ~= 4_400
        // tokens (>4_000 at 0.80, <5_000 at 1.0)
        List<Msg> standaloneMsgs =
                List.of(userMessage("x".repeat(11_000)), userMessage("continue"));
        AgentState stateAt80 = AgentState.builder().context(standaloneMsgs).build();
        RuntimeContext rcAt80 = RuntimeContext.builder().agentState(stateAt80).build();
        CompactionMiddleware mwStandalone =
                new CompactionMiddleware(
                        null,
                        null,
                        CompactionConfig.builder()
                                .triggerRatio(0.80)
                                .reserved(20_000)
                                .keepMessages(1)
                                .keepTokens(0)
                                .flushBeforeCompact(false)
                                .build());
        List<Msg> seen = new ArrayList<>();
        mwStandalone
                .onReasoning(
                        reactAgent,
                        rcAt80,
                        new ReasoningInput(standaloneMsgs, List.of(), null),
                        next -> {
                            seen.addAll(next.messages());
                            return Flux.empty();
                        })
                .blockLast();
        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, seen.get(0).getName());

        AgentState stateAt100 = AgentState.builder().context(standaloneMsgs).build();
        RuntimeContext rcAt100 = RuntimeContext.builder().agentState(stateAt100).build();
        List<Msg> seenAt100 = new ArrayList<>();
        new CompactionMiddleware(
                        null,
                        null,
                        CompactionConfig.builder()
                                .triggerRatio(1.0)
                                .reserved(20_000)
                                .keepMessages(1)
                                .keepTokens(0)
                                .flushBeforeCompact(false)
                                .build())
                .onReasoning(
                        reactAgent,
                        rcAt100,
                        new ReasoningInput(standaloneMsgs, List.of(), null),
                        next -> {
                            seenAt100.addAll(next.messages());
                            return Flux.empty();
                        })
                .blockLast();
        assertEquals(standaloneMsgs, seenAt100);
        assertEquals(
                ConversationCompactor.SUMMARY_MSG_NAME,
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), ratio80)
                        .prepareCandidate(
                                agent(),
                                RuntimeContext.empty(),
                                new ModelCallInput(below85, List.of(), null, mock(Model.class)),
                                1_000,
                                below85,
                                CompactionMiddlewareTest::textVolume,
                                m -> textVolume(List.of(m)))
                        .block()
                        .history()
                        .get(0)
                        .getName());
    }

    @Test
    void explicitTriggerTokensOverridesTriggerRatio() {
        CompactionConfig explicitHigher =
                CompactionConfig.builder()
                        .triggerTokens(950)
                        .triggerRatio(0.50)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .build();
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), explicitHigher);
        List<Msg> history = List.of(userMessage("a".repeat(800)), userMessage("b".repeat(100)));

        CompactionMiddleware.Candidate candidate =
                middleware
                        .prepareCandidate(
                                agent(),
                                RuntimeContext.empty(),
                                new ModelCallInput(history, List.of(), null, mock(Model.class)),
                                1_000,
                                history,
                                CompactionMiddlewareTest::textVolume,
                                m -> textVolume(List.of(m)))
                        .block();

        assertNotNull(candidate);
        assertEquals(history, candidate.history());
    }

    @Test
    void defaultConfigKeepsLargeToolHistoryAppendOnlyBelowWatermark() {
        List<Msg> history = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String id = "call-" + i;
            history.add(
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    ToolUseBlock.builder()
                                            .id(id)
                                            .name("execute")
                                            .input(Map.of())
                                            .build())
                            .build());
            history.add(toolResultMessage(id, "execute", "x".repeat(2_500)));
        }
        history.add(userMessage("continue"));

        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null, new SuccessfulSummaryModel(), CompactionConfig.builder().build());
        ModelCallInput input = new ModelCallInput(history, List.of(), null, mock(Model.class));

        CompactionMiddleware.Candidate candidate =
                middleware
                        .prepareCandidate(
                                agent(),
                                RuntimeContext.empty(),
                                input,
                                1_000_000,
                                history,
                                CompactionMiddlewareTest::textVolume,
                                m -> textVolume(List.of(m)))
                        .block();

        assertNotNull(candidate);
        assertSame(input, candidate.input());
        assertEquals(history, candidate.history());
    }

    @Test
    void overflowRecoveryForcesCompactionWithDefaultConfig() {
        AtomicInteger calls = new AtomicInteger();
        ChatModelBase model =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "overflow-default-config";
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() == 0) {
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("recovered")
                                                                .build()))
                                        .build());
                    }
                };
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null, new SuccessfulSummaryModel(), CompactionConfig.builder().build());
        ReActAgent reactAgent =
                ReActAgent.builder()
                        .name("overflow-default-test")
                        .model(model)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .middleware(middleware.overflowRecovery())
                        .build();
        RuntimeContext ctx = context("user", "overflow-default-session");
        var run =
                reactAgent.prepareCall(
                        List.of(userMessage("old context" + PAD), userMessage("latest request")),
                        ctx);

        assertEquals("recovered", run.stream().blockLast(Duration.ofSeconds(10)).getTextContent());
        assertEquals(2, calls.get());
        assertEquals(AgentRun.Status.COMPLETED, run.status());
    }

    @Test
    void zeroTokenTailClampUsesSingleMessageFallbackAndHonorsExplicitMessageMode() {
        CompactionConfig maxZero = CompactionConfig.builder().keepTokensMax(0).build();
        CompactionConfig resolvedMaxZero = maxZero.resolveForConversationBudget(1_000_000);
        assertEquals(0, resolvedMaxZero.getKeepTokens());
        assertEquals(1, resolvedMaxZero.getKeepMessages());

        CompactionConfig tight =
                CompactionConfig.builder().build().resolveForRequestBudget(1, 1_000, 900);
        assertEquals(0, tight.getKeepTokens());
        assertEquals(1, tight.getKeepMessages());

        CompactionConfig explicitMessageMode =
                CompactionConfig.builder()
                        .keepTokens(0)
                        .keepMessages(5)
                        .build()
                        .resolveForRequestBudget(1_000, 1_000, 0);
        assertEquals(0, explicitMessageMode.getKeepTokens());
        assertEquals(5, explicitMessageMode.getKeepMessages());

        CompactionConfig lowerTrigger =
                CompactionConfig.builder()
                        .triggerTokens(100_000)
                        .build()
                        .resolveForRequestBudget(900_000, 1_000_000, 10_000);
        assertEquals(100_000, lowerTrigger.getTriggerTokens());
        assertEquals(50_000, lowerTrigger.getKeepTokens());
    }

    @Test
    void truncationFallbackHandlesNullJournalAgentIdAndBlankSessionAndDefaultSession() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        Model truncatedSummary =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "truncated-summary";
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(ChatResponse.builder().finishReason("length").build());
                    }
                };
        CompactionConfig cfg =
                CompactionConfig.builder()
                        .triggerTokens(10)
                        .keepTokens(0)
                        .keepMessages(1)
                        .flushBeforeCompact(false)
                        .build();

        // 1. A null journalAgentId falls back to agent.getName().
        Msg oldMsg = userMessage("old-" + PAD);
        Msg latestMsg = userMessage("latest");
        List<Msg> history = List.of(oldMsg, latestMsg);
        AgentState mockState = AgentState.builder().context(history).build();
        RuntimeContext rc =
                RuntimeContext.builder()
                        .userId("user")
                        .sessionId("session")
                        .agentState(mockState)
                        .build();
        var mockJournal =
                store.open(new ThreadKey("user", "compaction-test-agent", "session", "main"), rc);
        var mockRecorder = new InvocationRecorder(mockJournal, "turn-1");
        try {
            rc.put(InvocationRecorder.CONTEXT_KEY, mockRecorder);
            mockRecorder.captureState(mockState, "test");
            mockRecorder.flush().block();
            CompactionMiddleware middleware =
                    new CompactionMiddleware(
                            null, truncatedSummary, cfg, null, false, null, null, store, null);
            CompactionMiddleware.Candidate candidate =
                    middleware
                            .prepareCandidate(
                                    agent(),
                                    rc,
                                    new ModelCallInput(history, List.of(), null, mock(Model.class)),
                                    1_000,
                                    history,
                                    CompactionMiddlewareTest::textVolume,
                                    m -> textVolume(List.of(m)))
                            .block();
            assertNotNull(candidate);
            assertEquals(2, candidate.history().size());
            assertTrue(
                    candidate
                            .history()
                            .get(0)
                            .getTextContent()
                            .contains("agentId=\"compaction-test-agent\", sessionId=\"session\""));
            assertSame(latestMsg, candidate.history().get(1));

            // 2. Blank sessionId skips fallback cleanly without throwing.
            RuntimeContext blankRc =
                    RuntimeContext.builder()
                            .userId("user")
                            .sessionId("   ")
                            .agentState(mockState)
                            .build();
            blankRc.put(InvocationRecorder.CONTEXT_KEY, mockRecorder);
            CompactionMiddleware.Candidate blankCandidate =
                    middleware
                            .prepareCandidate(
                                    agent(),
                                    blankRc,
                                    new ModelCallInput(history, List.of(), null, mock(Model.class)),
                                    1_000,
                                    history,
                                    CompactionMiddlewareTest::textVolume,
                                    m -> textVolume(List.of(m)))
                            .block();
            assertNotNull(blankCandidate);
            assertEquals(history, blankCandidate.history());
        } finally {
            mockRecorder.close();
        }

        // 3. ReActAgent with defaultSessionId and null sessionId in RuntimeContext uses threadKey.
        ReActAgent reactAgent =
                ReActAgent.builder()
                        .name("react-default")
                        .defaultSessionId("custom-default-session")
                        .model(truncatedSummary)
                        .threadJournalStore(store)
                        .build();
        AgentState reactState = AgentState.builder().context(history).build();
        RuntimeContext emptySessionRc =
                RuntimeContext.builder().userId("user").agentState(reactState).build();
        var reactJournal = store.open(reactAgent.threadKey(emptySessionRc), emptySessionRc);
        var reactRecorder = new InvocationRecorder(reactJournal, "turn-2");
        try {
            emptySessionRc.put(InvocationRecorder.CONTEXT_KEY, reactRecorder);
            reactRecorder.captureState(reactState, "test");
            reactRecorder.flush().block();
            CompactionMiddleware middleware =
                    new CompactionMiddleware(
                            null, truncatedSummary, cfg, null, false, null, null, store, null);
            CompactionMiddleware.Candidate candidate =
                    middleware
                            .prepareCandidate(
                                    reactAgent,
                                    emptySessionRc,
                                    new ModelCallInput(history, List.of(), null, truncatedSummary),
                                    1_000,
                                    history,
                                    CompactionMiddlewareTest::textVolume,
                                    m -> textVolume(List.of(m)))
                            .block();
            assertNotNull(candidate);
            assertEquals(2, candidate.history().size());
            assertTrue(
                    candidate
                            .history()
                            .get(0)
                            .getTextContent()
                            .contains(
                                    "agentId=\"react-default\","
                                            + " sessionId=\"custom-default-session\""));
            assertSame(latestMsg, candidate.history().get(1));
        } finally {
            reactRecorder.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void truncationCheckpointsFallbackStateOnlyWhenItMatchesCurrentHistory(
            boolean reactAgent, boolean matchingState) {
        var store = new InMemoryThreadJournalStore();
        var rc = context("user", "session");
        var key = new ThreadKey("user", "compaction-test-agent", "session", "main");
        var journal = store.open(key, rc);
        var old = userMessage("old-" + PAD);
        var latest = userMessage("latest");
        var history = List.of(old, latest);
        var agent = reactAgent ? mock(ReActAgent.class) : mock(Agent.class);
        when(agent.getName()).thenReturn(key.agentId());
        var fallbackState =
                AgentState.builder()
                        .context(matchingState ? history : List.of(old, userMessage("other")))
                        .build();
        if (agent instanceof ReActAgent react) {
            when(react.threadKey(rc)).thenReturn(key);
            when(react.getAgentState(rc)).thenReturn(fallbackState);
        } else {
            when(agent.getAgentState()).thenReturn(fallbackState);
        }
        var summary = mock(Model.class);
        when(summary.stream(any(), any(), any()))
                .thenReturn(Flux.just(ChatResponse.builder().finishReason("length").build()));
        var config =
                CompactionConfig.builder()
                        .triggerTokens(10)
                        .keepTokens(0)
                        .keepMessages(1)
                        .flushBeforeCompact(false)
                        .build();
        var middleware =
                new CompactionMiddleware(
                        null, summary, config, null, false, null, null, store, null);
        var recorder = new InvocationRecorder(journal, "turn");
        try {
            rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
            var candidate =
                    middleware
                            .prepareCandidate(
                                    agent,
                                    rc,
                                    new ModelCallInput(history, List.of(), null, summary),
                                    1_000,
                                    history,
                                    CompactionMiddlewareTest::textVolume,
                                    msg -> textVolume(List.of(msg)))
                            .block();
            assertNotNull(candidate);
            var archived = ThreadHistory.transcript(journal).messages();
            if (matchingState) {
                assertTrue(candidate.history().get(0).getTextContent().contains("thread_history"));
                assertSame(latest, candidate.history().get(1));
                assertEquals(
                        history.stream().map(Msg::getId).toList(),
                        archived.stream().map(Msg::getId).toList());
            } else {
                assertEquals(history, candidate.history());
                assertTrue(archived.isEmpty());
            }
        } finally {
            recorder.close();
        }
    }

    /**
     * Verifies that dynamic compaction trigger budgets are derived from the primary reasoning
     * model's context window while summarization itself runs on the dedicated compaction model.
     */
    @Test
    void onReasoningUsesPrimaryModelContextWindowWhileSummarizingWithDedicatedCompactionModel() {
        Model primaryModel = fixedWindowModel("primary-small-window", 2_000);
        ChatModelBase dedicatedCompactionModel =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "dedicated-large-window";
                    }

                    @Override
                    public int getContextWindowSize() {
                        return 1_000_000;
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("dedicated-summary")
                                                                .build()))
                                        .finishReason("stop")
                                        .build());
                    }
                };

        ReActAgent agent = agent();
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(primaryModel);
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerMessages(0)
                        .triggerTokens(0)
                        .reserved(1_500)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .model(dedicatedCompactionModel)
                        .build();
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, dedicatedCompactionModel, config);

        List<Msg> downstream = new ArrayList<>();
        StepVerifier.create(
                        middleware.onReasoning(
                                agent,
                                context("user", "primary-window-session"),
                                input("previous context" + PAD.repeat(2), "latest request"),
                                next -> {
                                    downstream.addAll(next.messages());
                                    return Flux.empty();
                                }))
                .verifyComplete();

        String rendered =
                downstream.stream().map(Msg::getTextContent).collect(Collectors.joining(" "));
        assertTrue(
                rendered.contains("dedicated-summary"),
                () -> "expected dedicated compaction model summary: " + rendered);
    }

    /**
     * Verifies that overflow recovery preserves custom summary prompt and dedicated compaction
     * model from {@link CompactionConfig}.
     */
    @Test
    void overflowRecoveryPreservesCustomSummaryPromptAndDedicatedCompactionModel() {
        AtomicInteger primaryCalls = new AtomicInteger();
        List<List<Msg>> dedicatedInputs = new ArrayList<>();
        ChatModelBase primaryModel =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "primary-overflow";
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (primaryCalls.getAndIncrement() == 0) {
                            return Flux.error(new IllegalStateException("context_length_exceeded"));
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("recovered-answer")
                                                                .build()))
                                        .finishReason("stop")
                                        .build());
                    }
                };
        ChatModelBase dedicatedCompactionModel =
                new ChatModelBase() {
                    @Override
                    public String getModelName() {
                        return "dedicated-recovery-compactor";
                    }

                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        dedicatedInputs.add(List.copyOf(messages));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("recovered-summary")
                                                                .build()))
                                        .finishReason("stop")
                                        .build());
                    }
                };

        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerMessages(0)
                        .triggerTokens(Integer.MAX_VALUE)
                        .keepMessages(1)
                        .keepTokens(0)
                        .summaryPrompt("CUSTOM_RECOVERY_PROMPT:\n{messages}")
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .model(dedicatedCompactionModel)
                        .build();
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, config);
        ReActAgent agent =
                ReActAgent.builder()
                        .name("overflow-config-preservation")
                        .model(primaryModel)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .middleware(middleware.overflowRecovery())
                        .build();

        var ctx = context("user", "overflow-config-session");
        var run =
                agent.prepareCall(
                        List.of(userMessage("old context" + PAD), userMessage("latest request")),
                        ctx);

        assertEquals(
                "recovered-answer",
                run.stream().blockLast(Duration.ofSeconds(10)).getTextContent());
        assertEquals(2, primaryCalls.get());
        assertEquals(1, dedicatedInputs.size());
        assertTrue(
                dedicatedInputs
                        .get(0)
                        .get(0)
                        .getTextContent()
                        .startsWith("CUSTOM_RECOVERY_PROMPT:"),
                () -> "expected custom recovery prompt: " + dedicatedInputs.get(0));
    }

    /**
     * Regression test for R1: overflow recovery derives the strategy budget from the overflowing
     * model's effective input allowance rather than {@link CompactionConfig#FALLBACK_TRIGGER_TOKENS}.
     */
    @Test
    void overflowRecoveryDerivesStrategyBudgetFromOverflowingModelInputAllowance() {
        Model primaryModel = fixedWindowModel("primary-8k", 8_192);
        List<Msg> original = recoveryConversationFixture();
        AgentState state = AgentState.builder().context(original).build();
        RuntimeContext ctx = RuntimeContext.builder().agentState(state).build();
        AtomicInteger recordedBudget = new AtomicInteger(-1);
        CompactionConfig config =
                recoveryStrategyConfig(
                        request -> {
                            recordedBudget.set(request.tokenBudget());
                            if (request.messages().get(0).getTextContent().length()
                                    <= request.tokenBudget()) {
                                return Mono.just(Optional.of(request.messages()));
                            }
                            return Mono.just(
                                    Optional.of(
                                            List.of(
                                                    userMessage("short summary"),
                                                    request.messages()
                                                            .get(request.messages().size() - 1))));
                        });
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, config);
        HarnessContextBuilder builder =
                new HarnessContextBuilder(ContextPolicy.defaults(), middleware, null);
        ReActAgent agent = agent();
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(primaryModel);
        when(agent.getModelRequestPreparer()).thenReturn(builder);

        AtomicInteger providerCalls = new AtomicInteger();
        AtomicReference<List<Msg>> acceptedMessages = new AtomicReference<>();
        StepVerifier.create(
                        middleware
                                .overflowRecovery()
                                .onReasoning(
                                        agent,
                                        ctx,
                                        new ReasoningInput(original, List.of(), null),
                                        ri ->
                                                builder.prepare(
                                                                agent,
                                                                ctx,
                                                                new ModelCallInput(
                                                                        ri.messages(),
                                                                        ri.tools(),
                                                                        ri.options(),
                                                                        primaryModel),
                                                                "call-" + providerCalls.get(),
                                                                ModelRequestPreparer.Purpose
                                                                        .REASONING)
                                                        .flatMapMany(
                                                                prepared -> {
                                                                    providerCalls.incrementAndGet();
                                                                    if (prepared.messages().stream()
                                                                            .anyMatch(
                                                                                    m ->
                                                                                            m.getTextContent()
                                                                                                            .length()
                                                                                                    > 8_192)) {
                                                                        return Flux.error(
                                                                                new IllegalStateException(
                                                                                        "context_length_exceeded"));
                                                                    }
                                                                    acceptedMessages.set(
                                                                            prepared.messages());
                                                                    return Flux.empty();
                                                                })))
                .verifyComplete();

        long expectedBudget =
                HarnessContextBuilder.effectiveInputLimit(
                        ContextPolicy.defaults(),
                        null,
                        new ModelCallInput(List.of(), List.of(), null, primaryModel));
        assertEquals((int) expectedBudget, recordedBudget.get());
        assertEquals(2, providerCalls.get());
        assertNotNull(acceptedMessages.get());
        assertTrue(
                acceptedMessages.get().stream()
                        .anyMatch(m -> "short summary".equals(m.getTextContent())));
        assertTrue(
                acceptedMessages.get().stream().anyMatch(m -> "latest".equals(m.getTextContent())));
        assertEquals(2, state.getContext().size());
        assertEquals("short summary", state.getContext().get(0).getTextContent());
        assertEquals("latest", state.getContext().get(1).getTextContent());
    }

    /**
     * Regression test for R1 with an undeclared model window: overflow recovery learns the limit
     * from the provider error before computing the strategy's token budget.
     */
    @Test
    void overflowRecoveryDerivesStrategyBudgetFromLearnedWindow() {
        Model primaryModel = fixedWindowModel("undeclared-learned-8k", 0);
        LearnedContextWindows learnedWindows = new LearnedContextWindows();
        List<Msg> original = recoveryConversationFixture();
        AgentState state = AgentState.builder().context(original).build();
        RuntimeContext ctx = RuntimeContext.builder().agentState(state).build();
        AtomicInteger recordedBudget = new AtomicInteger(-1);
        CompactionConfig config =
                recoveryStrategyConfig(
                        request -> {
                            recordedBudget.set(request.tokenBudget());
                            if (request.messages().get(0).getTextContent().length()
                                    <= request.tokenBudget()) {
                                return Mono.just(Optional.of(request.messages()));
                            }
                            return Mono.just(
                                    Optional.of(
                                            List.of(
                                                    userMessage("short summary"),
                                                    request.messages()
                                                            .get(request.messages().size() - 1))));
                        });
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, null, config, learnedWindows);
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        ContextPolicy.defaults(),
                        middleware,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        learnedWindows);
        ReActAgent agent = agent();
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(primaryModel);
        when(agent.getModelRequestPreparer()).thenReturn(builder);

        AtomicInteger providerCalls = new AtomicInteger();
        StepVerifier.create(
                        middleware
                                .overflowRecovery()
                                .onReasoning(
                                        agent,
                                        ctx,
                                        new ReasoningInput(original, List.of(), null),
                                        ri ->
                                                builder.prepare(
                                                                agent,
                                                                ctx,
                                                                new ModelCallInput(
                                                                        ri.messages(),
                                                                        ri.tools(),
                                                                        ri.options(),
                                                                        primaryModel),
                                                                "call-" + providerCalls.get(),
                                                                ModelRequestPreparer.Purpose
                                                                        .REASONING)
                                                        .flatMapMany(
                                                                prepared -> {
                                                                    providerCalls.incrementAndGet();
                                                                    if (prepared.messages().stream()
                                                                            .anyMatch(
                                                                                    m ->
                                                                                            m.getTextContent()
                                                                                                            .length()
                                                                                                    > 8_192)) {
                                                                        return Flux.error(
                                                                                new IllegalStateException(
                                                                                        "context_length_exceeded:"
                                                                                            + " maximum"
                                                                                            + " context"
                                                                                            + " length"
                                                                                            + " is 8192"
                                                                                            + " tokens"));
                                                                    }
                                                                    return Flux.empty();
                                                                })))
                .verifyComplete();

        long expectedBudget =
                HarnessContextBuilder.effectiveInputLimit(
                        ContextPolicy.defaults(),
                        learnedWindows,
                        new ModelCallInput(List.of(), List.of(), null, primaryModel));
        assertEquals(8_192, learnedWindows.effectiveWindow(primaryModel));
        assertEquals((int) expectedBudget, recordedBudget.get());
        assertEquals(2, providerCalls.get());
        assertEquals("latest", state.getContext().get(1).getTextContent());
    }

    /**
     * Regression test for R2: a strategy candidate with broken tool-call pairs is rejected before
     * mutating session history or invoking the provider retry.
     */
    @Test
    void overflowRecoveryRejectsInvalidToolPairStrategyCandidateWithoutOverwritingHistory() {
        Model primaryModel = fixedWindowModel("primary-8k-invalid-pairs", 8_192);
        List<Msg> original = recoveryConversationFixture();
        AgentState state = AgentState.builder().context(original).build();
        RuntimeContext ctx = RuntimeContext.builder().agentState(state).build();
        CompactionConfig config =
                recoveryStrategyConfig(
                        request -> Mono.just(Optional.of(request.messages().subList(2, 4))));
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, config);
        HarnessContextBuilder builder =
                new HarnessContextBuilder(ContextPolicy.defaults(), middleware, null);
        ReActAgent agent = agent();
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(primaryModel);
        when(agent.getModelRequestPreparer()).thenReturn(builder);

        AtomicInteger providerCalls = new AtomicInteger();
        StepVerifier.create(
                        middleware
                                .overflowRecovery()
                                .onReasoning(
                                        agent,
                                        ctx,
                                        new ReasoningInput(original, List.of(), null),
                                        ri ->
                                                builder.prepare(
                                                                agent,
                                                                ctx,
                                                                new ModelCallInput(
                                                                        ri.messages(),
                                                                        ri.tools(),
                                                                        ri.options(),
                                                                        primaryModel),
                                                                "call-" + providerCalls.get(),
                                                                ModelRequestPreparer.Purpose
                                                                        .REASONING)
                                                        .flatMapMany(
                                                                prepared -> {
                                                                    providerCalls.incrementAndGet();
                                                                    if (prepared.messages().stream()
                                                                            .anyMatch(
                                                                                    m ->
                                                                                            m.getTextContent()
                                                                                                            .length()
                                                                                                    > 8_192)) {
                                                                        return Flux.error(
                                                                                new IllegalStateException(
                                                                                        "context_length_exceeded"));
                                                                    }
                                                                    return Flux.empty();
                                                                })))
                .expectErrorSatisfies(
                        error -> {
                            assertTrue(error instanceof IllegalArgumentException);
                            assertTrue(
                                    error.getMessage()
                                            .contains("Tool result without matching call: 1"),
                                    () -> "unexpected error: " + error.getMessage());
                        })
                .verify();

        assertEquals(1, providerCalls.get());
        assertEquals(original, state.getContext());
    }

    /**
     * Regression test for R2: a strategy candidate that still exceeds the model's input allowance
     * is rejected before mutating session history or invoking the provider retry.
     */
    @Test
    void overflowRecoveryRejectsOverBudgetStrategyCandidateWithoutOverwritingHistory() {
        Model primaryModel = fixedWindowModel("primary-8k-over-budget", 8_192);
        List<Msg> original = recoveryConversationFixture();
        AgentState state = AgentState.builder().context(original).build();
        RuntimeContext ctx = RuntimeContext.builder().agentState(state).build();
        CompactionConfig config =
                recoveryStrategyConfig(
                        request ->
                                Mono.just(
                                        Optional.of(
                                                List.of(
                                                        userMessage("x".repeat(20_000)),
                                                        request.messages().get(3)))));
        CompactionMiddleware middleware = new CompactionMiddleware(null, null, config);
        HarnessContextBuilder builder =
                new HarnessContextBuilder(ContextPolicy.defaults(), middleware, null);
        ReActAgent agent = agent();
        when(agent.getModel(any(RuntimeContext.class))).thenReturn(primaryModel);
        when(agent.getModelRequestPreparer()).thenReturn(builder);

        AtomicInteger providerCalls = new AtomicInteger();
        StepVerifier.create(
                        middleware
                                .overflowRecovery()
                                .onReasoning(
                                        agent,
                                        ctx,
                                        new ReasoningInput(original, List.of(), null),
                                        ri ->
                                                builder.prepare(
                                                                agent,
                                                                ctx,
                                                                new ModelCallInput(
                                                                        ri.messages(),
                                                                        ri.tools(),
                                                                        ri.options(),
                                                                        primaryModel),
                                                                "call-" + providerCalls.get(),
                                                                ModelRequestPreparer.Purpose
                                                                        .REASONING)
                                                        .flatMapMany(
                                                                prepared -> {
                                                                    providerCalls.incrementAndGet();
                                                                    if (prepared.messages().stream()
                                                                            .anyMatch(
                                                                                    m ->
                                                                                            m.getTextContent()
                                                                                                            .length()
                                                                                                    > 8_192)) {
                                                                        return Flux.error(
                                                                                new IllegalStateException(
                                                                                        "context_length_exceeded"));
                                                                    }
                                                                    return Flux.empty();
                                                                })))
                .expectError(ContextBudgetExceededException.class)
                .verify();

        assertEquals(1, providerCalls.get());
        assertEquals(original, state.getContext());
    }

    private static List<Msg> recoveryConversationFixture() {
        return List.of(
                Msg.builder().role(MsgRole.USER).textContent("上下文".repeat(3000)).build(),
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("1")
                                        .name("lookup")
                                        .input(Map.of())
                                        .content("{}")
                                        .build())
                        .build(),
                toolResultMessage("1", "lookup", "ok"),
                Msg.builder().role(MsgRole.USER).textContent("latest").build());
    }

    private static CompactionConfig recoveryStrategyConfig(
            ConversationCompactionStrategy strategy) {
        return CompactionConfig.builder()
                .triggerMessages(0)
                .triggerTokens(0)
                .keepMessages(1)
                .keepTokens(0)
                .flushBeforeCompact(false)
                .strategy(strategy)
                .build();
    }

    private static Model fixedWindowModel(String name, int contextWindowSize) {
        return new ChatModelBase() {
            @Override
            public String getModelName() {
                return name;
            }

            @Override
            public int getContextWindowSize() {
                return contextWindowSize;
            }

            @Override
            protected Flux<ChatResponse> doStream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.error(
                        new AssertionError("primary model must not perform summarization"));
            }
        };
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
