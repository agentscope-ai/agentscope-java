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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentExecutionHost;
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
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.core.util.MessageUtils;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class SopAgentResumeTest {

    private static final String LOOKUP_ID = "call-1";
    private final SopInput request =
            new SopInput.Messages(List.of(new UserMessage("Read a record")));
    private final AtomicInteger lookups = new AtomicInteger();
    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();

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
        MiddlewareBase gate = failingGate(failure);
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
            assertEquals(
                    List.of(local ? "local record" : "external record"), savedLookups(delegate));
        }
    }

    private List<String> savedLookups(ReActAgent agent) {
        return agent.getAgentState(context).getContext().stream()
                .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                .filter(result -> LOOKUP_ID.equals(result.getId()))
                .map(result -> ((TextBlock) result.getOutput().get(0)).getText())
                .toList();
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

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void abandoningAParkedAttemptClosesOnlyItsOwnRequest(
            boolean local, boolean journal, @TempDir Path root) {
        var calls = new AtomicInteger();
        var model =
                model(
                        false,
                        messages -> {
                            int call = calls.incrementAndGet();
                            if (call <= 2) {
                                return new ToolUseBlock(
                                        LOOKUP_ID,
                                        "lookup",
                                        Map.of("record", call == 1 ? "A" : "B"));
                            }
                            return reply(messages, false);
                        });
        var builder =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup());
        if (journal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        else builder.stateStore(new JsonFileAgentStateStore(root));
        try (var delegate = builder.build()) {
            var ctx = RuntimeContext.builder().userId("alice").sessionId("report").build();
            var other = RuntimeContext.builder(ctx).userId("bob").build();
            var step = new SopStep("Read", "Look up the record", SopAgent.from(delegate), null, 1);
            var sop = new Sop("report", List.of(step));
            var original = new SopEngine(sop);
            var stop = new SopInput.Interrupt();
            var first = answerRequest(collect(original.streamEvents(request, ctx)), local, "A");
            assertEquals(SopPhase.AWAITING, original.phase());
            if (journal) {
                assertEquals(
                        Set.of(LOOKUP_ID),
                        ThreadInteractions.pending(delegate.threadJournal(ctx)).keySet());
            }

            var codec = JsonUtils.getJsonCodec();
            var saved = codec.fromJson(codec.toJson(original.state()), SopRunState.class);
            var restored = new SopEngine(sop, saved);
            delegate.clearStateCache();
            StepVerifier.create(restored.streamEvents(stop, other).then())
                    .verifyError(IllegalStateException.class);
            assertEquals(SopPhase.AWAITING, restored.phase());
            StepVerifier.create(restored.streamEvents(stop, ctx).then()).verifyComplete();
            assertEquals(SopPhase.PENDING, restored.phase());
            assertTrue(restored.state().steps().get(0).getVerifications().isEmpty());
            assertEquals(1, model.getCallCount());
            assertEquals(0, lookups.get());
            delegate.clearStateCache();
            var history = delegate.getAgentState(ctx).getContext();
            assertTrue(history.stream().anyMatch(m -> "Read a record".equals(m.getTextContent())));
            assertTrue(MessageUtils.pendingToolUseIds(history).isEmpty());
            if (journal)
                assertTrue(ThreadInteractions.pending(delegate.threadJournal(ctx)).isEmpty());

            // Both rounds use the same tool call ID. Neither run can close the other's request.
            var second = answerRequest(collect(restored.streamEvents(ctx)), local, "B");
            StepVerifier.create(original.streamEvents(stop, ctx).then())
                    .verifyError(IllegalStateException.class);
            StepVerifier.create(original.streamEvents(second, ctx).then())
                    .verifyError(IllegalStateException.class);
            StepVerifier.create(restored.streamEvents(first, ctx).then())
                    .verifyError(IllegalStateException.class);
            assertEquals(SopPhase.AWAITING, restored.phase());
            assertEquals(2, model.getCallCount());
            assertEquals(0, lookups.get());
            StepVerifier.create(restored.streamEvents(second, ctx).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, restored.phase());
            assertEquals(
                    List.of(TextBlock.builder().text("B").build()),
                    restored.state().steps().get(0).getSubmission());
            assertEquals(3, model.getCallCount());
            assertEquals(local ? 1 : 0, lookups.get());
        }
    }

    @Test
    void cancellingAfterToolExecutionCannotReplayAnApprovalFromASavedRun(@TempDir Path root) {
        try (var agent = storedReader(root, localLookup(true), model(false))) {
            var sop = report(agent);
            var engine = new SopEngine(sop);
            var approval = answerRequest(collect(engine.streamEvents(request, context)), true, "");
            var codec = JsonUtils.getJsonCodec();
            var saved = codec.fromJson(codec.toJson(engine.state()), SopRunState.class);

            StepVerifier.create(
                            engine.streamEvents(approval, context)
                                    .ofType(ToolResultEndEvent.class)
                                    .next())
                    .expectNextCount(1)
                    .verifyComplete();
            assertEquals(1, lookups.get());
            agent.clearStateCache();
            var restored = new SopEngine(sop, saved);
            StepVerifier.create(restored.streamEvents(approval, context).then())
                    .verifyError(IllegalStateException.class);
            assertEquals(1, lookups.get());
            assertEquals(List.of("local record"), savedLookups(agent));
        }
    }

    @Test
    void theFirstExternalPromptCanBeAnsweredAfterImmediateCancellation(@TempDir Path root) {
        try (var agent = storedReader(root, externalLookup(), model(false))) {
            var engine = new SopEngine(report(agent));
            var prompt =
                    engine.streamEvents(request, context)
                            .ofType(RequireExternalExecutionEvent.class)
                            .next()
                            .block(Duration.ofSeconds(10));
            assertEquals(SopPhase.AWAITING, engine.phase());
            var reply = answerRequest(List.of(prompt), false, "external record");
            agent.clearStateCache();
            StepVerifier.create(engine.streamEvents(reply, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(
                    List.of(TextBlock.builder().text("external record").build()),
                    engine.state().steps().get(0).getSubmission());
        }
    }

    @Test
    void anActingFailureStillExposesTheSavedExternalRequest(@TempDir Path root) {
        var failure = new IllegalStateException("Post-acting check failed");
        var guard =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        var events = next.apply(input);
                        return input.toolCalls().stream()
                                        .anyMatch(call -> LOOKUP_ID.equals(call.getId()))
                                ? events.concatWith(Flux.error(failure))
                                : events;
                    }
                };
        try (var agent = storedReader(root, externalLookup(), model(false), guard)) {
            var engine = new SopEngine(report(agent));
            var prompts = new ArrayList<AgentEvent>();
            StepVerifier.create(
                            engine.streamEvents(request, context)
                                    .ofType(RequireExternalExecutionEvent.class))
                    .assertNext(prompts::add)
                    .expectErrorMatches(error -> error == failure)
                    .verify();
            assertEquals(SopPhase.AWAITING, engine.phase());
            agent.clearStateCache();
            var reply = answerRequest(prompts, false, "record");
            StepVerifier.create(engine.streamEvents(reply, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationAtTheReplyEventLeavesAResumableRun(boolean local, @TempDir Path root) {
        var rounds = new AtomicInteger();
        var model =
                model(
                        false,
                        messages ->
                                rounds.incrementAndGet() == 1
                                        ? new ToolUseBlock(LOOKUP_ID, "lookup", Map.of())
                                        : new ToolUseBlock(
                                                "done",
                                                "generate_response",
                                                Map.of(
                                                        "response",
                                                        Map.of("handover", "finished"))));
        try (var agent = storedReader(root, local ? localLookup(true) : externalLookup(), model)) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            Class<? extends AgentEvent> event =
                    local ? UserConfirmResultEvent.class : ExternalExecutionResultEvent.class;
            StepVerifier.create(engine.streamEvents(reply, context).ofType(event).next())
                    .expectNextCount(1)
                    .verifyComplete();
            agent.clearStateCache();
            var state = engine.state().steps().get(0);
            assertTrue(state.getVerifications().isEmpty());
            assertEquals(SopPhase.PENDING, state.getPhase());
            assertNull(state.getPendingReply());
            StepVerifier.create(engine.streamEvents(reply, context).then())
                    .verifyError(IllegalStateException.class);
            StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(0, lookups.get());
            if (!local) assertEquals(List.of("record"), savedLookups(agent));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellingWithABufferedPromptPreservesTheCommittedReplyId(boolean local) {
        var finished = new CountDownLatch(1);
        var buffer =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .doOnComplete(finished::countDown)
                                .onBackpressureBuffer();
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model(false))
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .middleware(buffer)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            // Read only the start events. The agent finishes while its prompt is queued.
            StepVerifier.create(engine.streamEvents(request, context), 2)
                    .expectNextCount(2)
                    .then(
                            () -> {
                                try {
                                    assertTrue(finished.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    throw new AssertionError(e);
                                }
                            })
                    .thenCancel()
                    .verify(Duration.ofSeconds(10));
            assertEquals(SopPhase.AWAITING, engine.phase());
            var pending = engine.state().steps().get(0).getPendingReply();
            assertEquals(local, pending.confirmation());
            StepVerifier.create(
                            engine.streamEvents(new SopInput.Interrupt(pending.replyId()), context)
                                    .then())
                    .verifyComplete();
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
            assertEquals(0, lookups.get());
        }
    }

    static MockModel twoToolModel(String secondTool) {
        var calls =
                ChatResponse.builder()
                        .content(
                                List.of(
                                        new ToolUseBlock(LOOKUP_ID, "lookup", Map.of()),
                                        new ToolUseBlock("call-2", secondTool, Map.of())))
                        .build();
        var done =
                new ToolUseBlock(
                        "done",
                        "generate_response",
                        Map.of("response", Map.of("handover", "finished")));
        var finished = ChatResponse.builder().content(List.of(done)).build();
        var rounds = new AtomicInteger();
        return new MockModel(messages -> List.of(rounds.incrementAndGet() == 1 ? calls : finished));
    }

    @Test
    void cancellingBeforeDeliveryKeepsTheLocalResultAndClosesTheUnseenRequest() throws Exception {
        var toolkit = localLookup(false);
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("remote")
                        .description("Remote record")
                        .parameters(Map.of("type", "object"))
                        .build());
        var acted = new CountDownLatch(1);
        var guard =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        var events = next.apply(input);
                        if (input.toolCalls().size() != 2) return events;
                        // Simulate asynchronous cleanup before the batch can be published.
                        return events.concatWith(
                                Flux.defer(
                                        () -> {
                                            acted.countDown();
                                            return Flux.never();
                                        }));
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(twoToolModel("remote"))
                        .toolkit(toolkit)
                        .middleware(guard)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var subscription = engine.streamEvents(request, context).subscribe();
            try {
                assertTrue(acted.await(5, TimeUnit.SECONDS));
            } finally {
                subscription.dispose();
            }
            assertEquals(SopPhase.PENDING, engine.phase());
            StepVerifier.create(engine.streamEvents(context).then())
                    .expectComplete()
                    .verify(Duration.ofSeconds(5));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, lookups.get());
            assertEquals(List.of("local record"), savedLookups(agent));
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellingAPartialReplyResolvesTheEntireJournalBatch(boolean local) {
        var model = twoToolModel("lookup");
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            var journal = agent.threadJournal(context);
            assertEquals(Set.of(LOOKUP_ID, "call-2"), ThreadInteractions.pending(journal).keySet());
            Class<? extends AgentEvent> event =
                    local ? UserConfirmResultEvent.class : ExternalExecutionResultEvent.class;
            StepVerifier.create(engine.streamEvents(reply, context).ofType(event).next())
                    .expectNextCount(1)
                    .verifyComplete();
            assertEquals(SopPhase.PENDING, engine.phase());

            StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertTrue(ThreadInteractions.pending(journal).isEmpty());
            assertEquals(journal.head().seq(), ThreadCheckpoints.exportSnapshot(journal).asOfSeq());
            assertEquals(0, lookups.get());
            assertEquals(2, model.getCallCount());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,true"})
    void interruptAtTheReplyEventStopsBeforeActing(boolean local, boolean partial) {
        var model = partial ? twoToolModel("lookup") : model(false);
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            Class<? extends AgentEvent> result =
                    local ? UserConfirmResultEvent.class : ExternalExecutionResultEvent.class;
            var interrupt = engine.streamEvents(new SopInput.Interrupt(), context);
            var events =
                    collect(
                            engine.streamEvents(reply, context)
                                    .concatMap(
                                            event ->
                                                    result.isInstance(event)
                                                            ? interrupt.concatWithValues(event)
                                                            : Flux.just(event)));
            only(events, result);
            assertInterruptedBeforeActing(engine, agent, model, events, local);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,true"})
    void interruptWhileActingMiddlewareWaitsStopsTheApprovedBatch(boolean local, boolean partial)
            throws Exception {
        var waiting = new CountDownLatch(1);
        var release = Sinks.<Void>empty();
        var guard =
                new MiddlewareBase() {
                    private int batches;

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        if (++batches != 2) return next.apply(input);
                        waiting.countDown();
                        return release.asMono().thenMany(Flux.defer(() -> next.apply(input)));
                    }
                };
        var model = partial ? twoToolModel("lookup") : model(false);
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .middleware(guard)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            var resumed = engine.streamEvents(reply, context).collectList().toFuture();
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
                collect(engine.streamEvents(new SopInput.Interrupt(), context));
            } finally {
                release.tryEmitEmpty();
            }
            assertInterruptedBeforeActing(
                    engine, agent, model, resumed.get(5, TimeUnit.SECONDS), local);
        }
    }

    private void assertInterruptedBeforeActing(
            SopEngine engine,
            ReActAgent agent,
            MockModel model,
            List<AgentEvent> events,
            boolean local) {
        assertEquals(0, lookups.get());
        assertTrue(events.stream().noneMatch(RequireUserConfirmEvent.class::isInstance));
        assertTrue(events.stream().noneMatch(RequireExternalExecutionEvent.class::isInstance));
        assertEquals(SopPhase.PENDING, engine.phase());
        var step = engine.state().steps().get(0);
        assertNull(step.getPendingReply());
        assertTrue(step.getVerifications().isEmpty());
        assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
        assertEquals(1, model.getCallCount());
        if (!local) assertEquals(List.of("record"), savedLookups(agent));

        StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
        assertEquals(SopPhase.COMPLETED, engine.phase());
        assertEquals(0, lookups.get());
    }

    @Test
    void cancellingAtTheFirstToolStartLeavesNoOrphanCallsOnResume() {
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(twoToolModel("lookup"))
                        .toolkit(localLookup(false))
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            StepVerifier.create(
                            engine.streamEvents(request, context)
                                    .ofType(ToolResultStartEvent.class)
                                    .next())
                    .expectNextCount(1)
                    .expectComplete()
                    .verify(Duration.ofSeconds(5));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());

            collect(engine.streamEvents(context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertTrue(
                    MessageUtils.pendingToolUseIds(agent.getAgentState(context).getContext())
                            .isEmpty());
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
        }
    }

    @Test
    void failedFinalCheckConsumesTheDirectResultWithoutPublishingIt(@TempDir Path root) {
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("lookup")
                                .description("Read a record")
                                .inputSchema(Map.of("type", "object"))
                                .returnDirect(true)) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(PermissionDecision.allow("Read a record"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(ToolResultBlock.suspended(param.getToolUseBlock()));
                    }
                });
        var failure = new IllegalStateException("Final answer check failed");
        try (var agent = storedReader(root, toolkit, model(false), failingGate(failure))) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(
                            collect(engine.streamEvents(request, context)),
                            false,
                            "private result");
            StepVerifier.create(engine.streamEvents(reply, context))
                    .thenConsumeWhile(event -> !(event instanceof ExternalExecutionResultEvent))
                    .expectErrorMatches(error -> error == failure)
                    .verify();
            assertEquals(SopPhase.PENDING, engine.phase());
            var state = engine.state().steps().get(0);
            assertNull(state.getPendingReply());
            assertTrue(state.getVerifications().isEmpty());
            agent.clearStateCache();
            assertTrue(
                    MessageUtils.pendingToolUseIds(agent.getAgentState(context).getContext())
                            .isEmpty());
            StepVerifier.create(engine.streamEvents(reply, context).then())
                    .verifyError(IllegalStateException.class);
        }
    }

    private static MiddlewareBase failingGate(RuntimeException failure) {
        return new MiddlewareBase() {
            @Override
            public Mono<FinalAnswerDecision> onFinalAnswer(
                    RuntimeContext context, FinalAnswerInput input) {
                return Mono.error(failure);
            }
        };
    }

    static Sop report(ReActAgent reader) {
        return new Sop(
                "report",
                List.of(new SopStep("Read", "Look up the record", SopAgent.from(reader))));
    }

    private static ReActAgent storedReader(
            Path root, Toolkit toolkit, MockModel model, MiddlewareBase... middleware) {
        return ReActAgent.builder()
                .name("reader")
                .model(model)
                .toolkit(toolkit)
                .middlewares(List.of(middleware))
                .stateStore(new JsonFileAgentStateStore(root))
                .build();
    }

    static SopInput answerRequest(List<AgentEvent> paused, boolean local, String output) {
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

    @ParameterizedTest
    @CsvSource({
        "true,stop",
        "true,empty",
        "true,cached",
        "true,wrapped",
        "false,stop",
        "false,empty",
        "false,cached",
        "false,wrapped"
    })
    void middlewareShortCircuitLeavesTheUnconsumedReplyResumable(boolean local, String response) {
        var guard =
                new MiddlewareBase() {
                    private int calls;

                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        if (++calls != 2) return next.apply(input);
                        if (response.equals("empty")) return Flux.empty();
                        if (response.equals("stop")) return Flux.just(new RequestStopEvent("wait"));
                        var cached =
                                AssistantMessage.builder()
                                        .metadata(
                                                Map.of(
                                                        MessageMetadataKeys.STRUCTURED_OUTPUT,
                                                        Map.of("handover", "cached")))
                                        .build();
                        return Flux.just(new AgentResultEvent(cached));
                    }
                };
        var model = model(false);
        try (var agent = agent(local ? localLookup(true) : externalLookup(), model, guard)) {
            SopAgent reader = SopAgent.from(agent);
            if (response.equals("wrapped")) {
                reader = mock(SopAgent.class, delegatesTo(reader));
            }
            var engine =
                    new SopEngine(
                            new Sop(
                                    "report",
                                    List.of(new SopStep("Read", "Look up the record", reader))));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            var step = engine.state().steps().get(0);
            var pending = step.getPendingReply();
            collect(engine.streamEvents(reply, context));
            assertEquals(SopPhase.AWAITING, engine.phase());
            assertEquals(pending, step.getPendingReply());
            assertTrue(step.getVerifications().isEmpty());
            assertEquals(1, model.getCallCount());
            assertEquals(0, lookups.get());

            collect(engine.streamEvents(reply, context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(local ? 1 : 0, lookups.get());
            if (!local) assertEquals(List.of("record"), savedLookups(agent));
        }
    }

    @Test
    void hostPauseWaitsForExplicitResumeWithoutConsumingAnAttempt() {
        var host =
                new AgentExecutionHost() {
                    private int rounds;

                    @Override
                    public Mono<Void> beforeBoundary(
                            Boundary boundary, RuntimeContext ctx, AgentState state) {
                        return boundary == Boundary.REASONING && ++rounds == 1
                                ? Mono.error(new Paused())
                                : Mono.empty();
                    }

                    @Override
                    public Mono<Void> finish(
                            RuntimeContext ctx, Msg result, Supplier<Mono<Void>> continuation) {
                        return continuation.get();
                    }
                };
        var ctx = RuntimeContext.builder(context).put(AgentExecutionHost.class, host).build();
        var model =
                model(true, ignored -> TextBlock.builder().text("{\"handover\":\"ok\"}").build());
        try (var agent = agent(new Toolkit(), model)) {
            var engine = new SopEngine(report(agent));
            collect(engine.streamEvents(request, ctx));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
            assertEquals(1, host.rounds);
            assertEquals(0, model.getCallCount());

            collect(engine.streamEvents(ctx));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, model.getCallCount());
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
    void engineDoesNotRetryAfterMiddlewareStopsActing(boolean nativeOutput) {
        MockModel model =
                model(
                        nativeOutput,
                        ignored -> new ToolUseBlock("call-" + lookups.get(), "lookup", Map.of()));
        try (ReActAgent delegate = agent(localLookup(false), model, new StopAfterActing())) {
            var engine = new SopEngine(report(delegate));
            collect(engine.streamEvents(request, context));

            assertEquals(1, lookups.get());
            assertEquals(1, model.getCallCount());
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumingAfterMiddlewareStopsBeforeActingRunsTheOriginalBatch(boolean afterReasoning) {
        var model = twoToolModel("lookup");
        var guard =
                new MiddlewareBase() {
                    private boolean stopped;

                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        if (!afterReasoning || stopped) return next.apply(input);
                        stopped = true;
                        return next.apply(input).concatWithValues(new RequestStopEvent("pause"));
                    }

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        if (afterReasoning || stopped) return next.apply(input);
                        stopped = true;
                        return Flux.just(new RequestStopEvent("pause"));
                    }
                };
        try (var agent = agent(localLookup(false), model, guard)) {
            var engine = new SopEngine(report(agent));
            collect(engine.streamEvents(request, context));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
            assertEquals(0, lookups.get());
            assertEquals(1, model.getCallCount());

            collect(engine.streamEvents(context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(2, lookups.get());
            assertEquals(2, model.getCallCount());
            var history = agent.getAgentState(context).getContext();
            assertEquals(1, history.stream().filter(m -> "sop".equals(m.getName())).count());
            assertEquals(
                    1,
                    history.stream()
                            .filter(m -> "Read a record".equals(m.getTextContent()))
                            .count());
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
    void interruptAtTheDispatchCheckPreventsTheToolBodyFromRunning() {
        var toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .beforeToolCall(
                                        param -> ((ReActAgent) param.getAgent()).interrupt(context))
                                .build());
        toolkit.registerAgentTool(localLookup(false).getTool("lookup"));
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(twoToolModel("lookup"))
                        .toolkit(toolkit)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            collect(engine.streamEvents(request, context));
            assertEquals(0, lookups.get());
            assertEquals(SopPhase.PENDING, engine.phase());
            assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
            collect(engine.streamEvents(context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
        }
    }

    private ReActAgent.Builder interruptAfterLookup(MockModel model) {
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(localLookup(false).getTool("lookup"));
        // Signal at the actual end of the first call. A buffered event stream can
        // deliver its public notification after the second tool has already begun.
        var interrupt =
                new MiddlewareBase() {
                    @Override
                    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {
                        if (event instanceof ToolResultEndEvent end
                                && LOOKUP_ID.equals(end.getToolCallId())) {
                            ((ReActAgent) agent).interrupt(ctx);
                        }
                    }
                };
        return ReActAgent.builder()
                .name("reader")
                .model(model)
                .toolkit(toolkit)
                .middleware(interrupt);
    }

    @ParameterizedTest
    @CsvSource({
        "true,true,true", "true,true,false", "true,false,true", "true,false,false",
        "false,true,true", "false,true,false", "false,false,true", "false,false,false"
    })
    void ordinaryAgentPreservesCompletedToolOnInterrupt(
            boolean stream, boolean journal, boolean twoTools) {
        var builder = interruptAfterLookup(twoTools ? twoToolModel("lookup") : model(false));
        if (journal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        try (var agent = builder.build()) {
            List<Msg> inputs = List.of(new UserMessage("Read a record"));
            var result =
                    stream
                            ? only(
                                            collect(agent.streamEvents(inputs, context)),
                                            AgentResultEvent.class)
                                    .getResult()
                            : agent.call(inputs, context).block(Duration.ofSeconds(10));
            assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
            assertEquals(1, lookups.get());
            if (journal) agent.clearStateCache();
            assertEquals(List.of("local record"), savedLookups(agent));
        }
    }

    @Test
    void interruptBetweenSequentialToolsPreservesOnlyTheCompletedLookup() {
        try (var agent =
                interruptAfterLookup(twoToolModel("lookup"))
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var events = collect(engine.streamEvents(request, context));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertEquals(LOOKUP_ID, only(events, ToolResultStartEvent.class).getToolCallId());
            assertEquals(1, lookups.get());
            assertEquals(List.of("local record"), savedLookups(agent));

            collect(engine.streamEvents(context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, lookups.get());
        }
    }

    @Test
    void restoredPartialApprovalPromptsOnlyForTheUnansweredCall() {
        var guard =
                new MiddlewareBase() {
                    private int batches;

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        return ++batches == 2
                                ? Flux.just(new RequestStopEvent("pause"))
                                : next.apply(input);
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(twoToolModel("lookup"))
                        .toolkit(localLookup(true))
                        .middleware(guard)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var sop = report(agent);
            var engine = new SopEngine(sop);
            var first = answerRequest(collect(engine.streamEvents(request, context)), true, "");
            collect(engine.streamEvents(first, context));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertEquals(0, lookups.get());

            var codec = JsonUtils.getJsonCodec();
            var saved = codec.fromJson(codec.toJson(engine.state()), SopRunState.class);
            agent.clearStateCache();
            var restored = new SopEngine(sop, saved);
            var events = collect(restored.streamEvents(context));
            var ask = only(events, RequireUserConfirmEvent.class);
            assertEquals(
                    List.of("call-2"),
                    ask.getToolCalls().stream().map(ToolUseBlock::getId).toList());
            assertEquals(SopPhase.AWAITING, restored.phase());
            assertEquals(0, lookups.get());

            collect(restored.streamEvents(answerRequest(events, true, ""), context));
            assertEquals(SopPhase.COMPLETED, restored.phase());
            assertEquals(2, lookups.get());
            assertEquals(
                    List.of(LOOKUP_ID, "call-2"),
                    agent.getAgentState(context).getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(r -> "lookup".equals(r.getName()))
                            .map(ToolResultBlock::getId)
                            .sorted()
                            .toList());
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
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
        return localLookup(ask, returnDirect, lookups);
    }

    static Toolkit localLookup(boolean ask, boolean returnDirect, AtomicInteger lookups) {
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

    static Toolkit externalLookup() {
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

    static MockModel model(boolean nativeOutput) {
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
        return collect(sop.streamEvents(input, Handover.class, context));
    }

    private static List<AgentEvent> collect(Flux<AgentEvent> events) {
        return events.collectList().block(Duration.ofSeconds(10));
    }

    static void awaitSavedDecision(SopEngine engine) {
        // Disposal returns before the in-flight save and cancellation cleanup have settled.
        Flux.interval(Duration.ZERO, Duration.ofMillis(10))
                .filter(ignored -> engine.phase() == SopPhase.PENDING)
                .next()
                .block(Duration.ofSeconds(5));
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptedApprovalSaveLeavesTheStepReadyForAFreshAttempt(
            boolean cancel, @TempDir Path root) throws Exception {
        var failure = new IllegalStateException("Approval save failed");
        var store = new PausingStore(root);
        var model = model(false, messages -> new ToolUseBlock(LOOKUP_ID, "lookup", Map.of()));
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(localLookup(true))
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            var approval =
                    (SopInput.Confirmations)
                            answerRequest(collect(engine.streamEvents(request, context)), true, "");
            if (cancel) {
                store.cancelDuringSave(engine.streamEvents(approval, context), false);
                awaitSavedDecision(engine);
            } else {
                store.failure = failure;
                StepVerifier.create(engine.streamEvents(approval, context).then())
                        .expectErrorMatches(error -> error == failure)
                        .verify();
            }
            assertEquals(0, lookups.get());
            assertEquals(SopPhase.PENDING, engine.phase());
            assertNull(engine.state().steps().get(0).getPendingReply());
            agent.clearStateCache();
            var next = only(collect(engine.streamEvents(context)), RequireUserConfirmEvent.class);
            assertNotEquals(approval.replyId(), next.getReplyId());
            assertEquals(1, savedLookups(agent).size());
            assertEquals(0, lookups.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void retryQueuedDuringCancelledSaveCannotReopenTheRequest(
            boolean local, boolean legacy, @TempDir Path root) throws Exception {
        var store = new PausingStore(root);
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model(false))
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            var reply =
                    answerRequest(collect(engine.streamEvents(request, context)), local, "record");
            if (legacy) {
                var saved = engine.state();
                saved.steps().get(0).setPendingReply(null);
                engine =
                        new SopEngine(
                                report(agent),
                                new SopRunState(
                                        saved.id(),
                                        saved.inputs(),
                                        saved.steps(),
                                        saved.createdAt()));
            }
            store.intercept = true;
            var subscription = engine.streamEvents(reply, context).subscribe();
            try {
                assertTrue(store.writing.await(5, TimeUnit.SECONDS));
                subscription.dispose();
                // The retry queues on the same session before the first save completes.
                StepVerifier.create(engine.streamEvents(reply, context).then())
                        .then(() -> store.release.complete(null))
                        .expectError(IllegalStateException.class)
                        .verify(Duration.ofSeconds(10));
            } finally {
                store.release.complete(null);
            }
            assertEquals(SopPhase.PENDING, engine.phase());
            assertNull(engine.state().steps().get(0).getPendingReply());
            var other = RuntimeContext.builder(context).userId("other").build();
            StepVerifier.create(engine.streamEvents(other))
                    .verifyError(IllegalStateException.class);
            assertEquals(0, lookups.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void cancellationAfterSavingAPromptOrItsAbandonmentAllowsAFreshAttempt(
            boolean local, boolean abandon, @TempDir Path root) throws Exception {
        var store = new PausingStore(root);
        var calls = new AtomicInteger();
        var model =
                model(
                        false,
                        messages ->
                                calls.incrementAndGet() <= 2
                                        ? new ToolUseBlock(LOOKUP_ID, "lookup", Map.of())
                                        : reply(messages, false));
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model)
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            var stream = engine.streamEvents(request, context);
            if (abandon) {
                answerRequest(collect(stream), local, "record");
                stream = engine.streamEvents(new SopInput.Interrupt(), context);
            }
            // Disconnect after the state reaches disk but before the save notifies the caller.
            store.cancelDuringSave(stream, true);
            if (abandon) awaitSavedDecision(engine);
            assertEquals(SopPhase.PENDING, engine.phase());
            var step = engine.state().steps().get(0);
            assertNull(step.getPendingReply());
            assertTrue(step.getVerifications().isEmpty());
            agent.clearStateCache();
            var answer = answerRequest(collect(engine.streamEvents(context)), local, "record");
            assertEquals(SopPhase.AWAITING, engine.phase());
            assertEquals(2, calls.get());
            assertEquals(0, lookups.get());
            StepVerifier.create(engine.streamEvents(answer, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, step.getVerifications().size());
            assertEquals(local ? 1 : 0, lookups.get());
        }
    }

    @Test
    void confirmationSavedDuringErrorRecoveryCanStillBeAnswered(@TempDir Path root) {
        var store = new PausingStore(root);
        var failure = new IllegalStateException("Confirmation save failed");
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model(false))
                        .toolkit(localLookup(true))
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            var events = new ArrayList<AgentEvent>();
            store.failure = failure;
            StepVerifier.create(engine.streamEvents(request, context).doOnNext(events::add).then())
                    .expectErrorMatches(error -> error == failure)
                    .verify();
            assertEquals(SopPhase.AWAITING, engine.phase());
            assertEquals(0, lookups.get());
            agent.clearStateCache();
            var approval = answerRequest(events, true, "");
            StepVerifier.create(engine.streamEvents(approval, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, lookups.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedInterruptClearsTheRequestOnlyIfAbandonmentWasSaved(
            boolean local, @TempDir Path root) {
        var store = new PausingStore(root);
        var saveFailure = new IllegalStateException("Abandonment save failed");
        var afterSave = new IllegalStateException("Middleware failed after abandonment");
        var middleware =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        var events = next.apply(input);
                        return input.msgs().isEmpty()
                                ? events.concatWith(Flux.error(afterSave))
                                : events;
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model(false))
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .middleware(middleware)
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            collect(engine.streamEvents(request, context));
            var step = engine.state().steps().get(0);
            var pending = step.getPendingReply();
            var stop = new SopInput.Interrupt();
            store.failure = saveFailure;
            StepVerifier.create(engine.streamEvents(stop, context).then())
                    .expectErrorMatches(error -> error == saveFailure)
                    .verify();
            assertEquals(SopPhase.AWAITING, engine.phase());
            assertEquals(pending, step.getPendingReply());
            agent.clearStateCache();
            StepVerifier.create(engine.streamEvents(stop, context).then())
                    .expectErrorMatches(error -> error == afterSave)
                    .verify();
            assertEquals(SopPhase.PENDING, engine.phase());
            assertNull(step.getPendingReply());
            assertTrue(step.getVerifications().isEmpty());
            agent.clearStateCache();
            StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(0, lookups.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptWhileSavingAPromptDoesNotPublishIt(boolean local, @TempDir Path root)
            throws Exception {
        var store = new PausingStore(root);
        store.intercept = true;
        store.afterWrite = true;
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(twoToolModel("lookup"))
                        .toolkit(local ? localLookup(true) : externalLookup())
                        .stateStore(store)
                        .build()) {
            var engine = new SopEngine(report(agent));
            var running = engine.streamEvents(request, context).collectList().toFuture();
            try {
                assertTrue(store.writing.await(5, TimeUnit.SECONDS));
                collect(engine.streamEvents(new SopInput.Interrupt(), context));
            } finally {
                store.release.complete(null);
            }
            var events = running.get(5, TimeUnit.SECONDS);
            assertTrue(events.stream().noneMatch(RequireUserConfirmEvent.class::isInstance));
            assertTrue(events.stream().noneMatch(RequireExternalExecutionEvent.class::isInstance));
            assertEquals(SopPhase.PENDING, engine.phase());
            agent.clearStateCache();
            collect(engine.streamEvents(context));
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(0, lookups.get());
        }
    }

    private static final class PausingStore extends JsonFileAgentStateStore {
        private final CountDownLatch writing = new CountDownLatch(1);
        private final CompletableFuture<Void> release = new CompletableFuture<>();
        private volatile IllegalStateException failure;
        private volatile boolean intercept;
        private boolean afterWrite;

        PausingStore(Path root) {
            super(root);
        }

        void cancelDuringSave(Flux<AgentEvent> stream, boolean afterWrite)
                throws InterruptedException {
            this.afterWrite = afterWrite;
            intercept = true;
            var subscription = stream.subscribe();
            try {
                assertTrue(writing.await(5, TimeUnit.SECONDS));
            } finally {
                subscription.dispose();
                release.complete(null);
            }
        }

        @Override
        public void save(String userId, String sessionId, String key, State value) {
            var error = failure;
            if (error != null) {
                failure = null;
                throw error;
            }
            if (intercept && !afterWrite) pause();
            super.save(userId, sessionId, key, value);
            if (intercept && afterWrite) pause();
        }

        private void pause() {
            intercept = false;
            writing.countDown();
            // Cancellation may interrupt this worker. The store still waits for release.
            release.orTimeout(10, TimeUnit.SECONDS).join();
        }
    }
}
