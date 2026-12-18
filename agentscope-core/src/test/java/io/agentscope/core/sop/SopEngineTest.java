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

import static io.agentscope.core.sop.state.SopPhase.AWAITING;
import static io.agentscope.core.sop.state.SopPhase.COMPLETED;
import static io.agentscope.core.sop.state.SopPhase.FAILED;
import static io.agentscope.core.sop.state.SopPhase.PENDING;
import static io.agentscope.core.sop.state.SopPhase.RUNNING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.PublisherProbe;
import reactor.test.publisher.TestPublisher;

class SopEngineTest {

    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final SopInput.Messages request =
            new SopInput.Messages(
                    List.of(new UserMessage("Sales report"), new UserMessage("Use EUR")));

    @Test
    void eachStepWaitsForCompletionAndReceivesOnlyItsPredecessorsSubmission() {
        var source = TestPublisher.<AgentEvent>create();
        var progress = new CustomEvent("working");
        var first = new Scripted(Handover.class);
        first.replies.add(source.flux());
        var second = new Scripted(Handover.class, handover("summary"));
        var third = new Scripted(Handover.class, handover("final report"));
        var engine =
                engine(
                        new SopStep("Gather", "Read the figures", first),
                        new SopStep("Summarize", "Compute the total", second),
                        new SopStep("Publish", "Write the report", third));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Gather", 1))
                .then(() -> source.next(progress, handover("figures")))
                .expectNext(progress)
                .then(
                        () -> {
                            assertTrue(second.inputs.isEmpty());
                            assertTrue(third.inputs.isEmpty());
                            source.complete();
                        })
                .assertNext(ended("Gather", "completed"))
                .assertNext(started("Summarize", 1))
                .assertNext(ended("Summarize", "completed"))
                .assertNext(started("Publish", 1))
                .assertNext(ended("Publish", "completed"))
                .verifyComplete();

        assertEquals(COMPLETED, engine.phase());
        assertEquals(request.messages(), engine.state().inputs());
        assertEquals(request.messages(), first.given());
        assertHandover(second, "Gather", "figures");
        assertHandover(third, "Summarize", "summary");
        assertEquals(List.of(text("final report")), engine.state().steps().get(2).getSubmission());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        assertEquals(1, first.inputs.size());
        assertEquals(1, second.inputs.size());
        assertEquals(1, third.inputs.size());
    }

    @Test
    void refusalRetriesOnlyTheCurrentStepWithFeedbackAndHandsOffTheRevision() {
        var writer = new Scripted(Handover.class, handover("draft"), handover("revision"));
        var reviewer =
                new Scripted(
                        Verdict.class,
                        result(Map.of("passed", false, "message", "Include tax")),
                        result(Map.of("passed", true)));
        var publisher = new Scripted(Handover.class, handover("published"));
        var engine =
                engine(
                        new SopStep("Write", "Draft", writer, reviewer, 2),
                        new SopStep("Publish", "Publish it", publisher));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .assertNext(
                        event -> {
                            ended("Write", "pending").accept(event);
                            var draft = engine.state().steps().get(0);
                            assertEquals(PENDING, draft.getPhase());
                            assertNull(draft.getSubmission());
                            assertEquals(1, writer.inputs.size());
                            assertTrue(publisher.inputs.isEmpty());
                        })
                .assertNext(started("Write", 2))
                .assertNext(ended("Write", "completed"))
                .assertNext(started("Publish", 1))
                .assertNext(ended("Publish", "completed"))
                .verifyComplete();

        assertEquals(request.messages(), engine.state().inputs());
        assertEquals(COMPLETED, engine.phase());
        assertEquals(2, writer.inputs.size());
        var brief = ((SopInput.Messages) writer.inputs.get(1)).messages().get(0).getTextContent();
        assertTrue(brief.contains("Include tax"));
        assertTrue(brief.contains("attempt 2 of 2"));
        assertEquals(request.messages(), writer.given());
        var draft = engine.state().steps().get(0);
        assertEquals(2, draft.getVerifications().size());
        assertEquals("Include tax", draft.getVerifications().get(0).message());
        assertTrue(draft.getVerifications().get(1).passed());
        assertHandover(publisher, "Write", "revision");
    }

    @Test
    void exhaustingTheBudgetIsFinalAtTheEndEventAndAfterRestoration() {
        var writer = new Scripted(Handover.class, handover("draft"), handover("revision"));
        var refusal = result(Map.of("passed", false, "message", "Missing tax"));
        var reviewer = new Scripted(Verdict.class, refusal, refusal);
        var publisher = new Scripted(Handover.class);
        var sop =
                new Sop(
                        "report",
                        List.of(
                                new SopStep("Write", "Draft", writer, reviewer, 2),
                                new SopStep("Publish", "Publish it", publisher)));
        var engine = new SopEngine(sop);

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "pending"))
                .assertNext(started("Write", 2))
                .assertNext(
                        event -> {
                            ended("Write", "failed").accept(event);
                            assertEquals(FAILED, engine.phase());
                            var restored = new SopEngine(sop, snapshot(engine));
                            assertEquals(FAILED, restored.phase());
                            StepVerifier.create(restored.streamEvents(context)).verifyComplete();
                        })
                .verifyComplete();
        var draft = engine.state().steps().get(0);
        assertEquals(FAILED, draft.getPhase());
        assertEquals(2, draft.getVerifications().size());
        assertNull(draft.getSubmission());
        assertEquals(PENDING, engine.state().steps().get(1).getPhase());
        assertEquals(2, writer.inputs.size());
        assertEquals(2, reviewer.inputs.size());
        assertTrue(publisher.inputs.isEmpty());
    }

    @Test
    void stoppingAfterARefusalPreservesTheRequestAndAttemptCount() {
        var writer = new Scripted(Handover.class, handover("draft"), handover("revision"));
        var reviewer =
                new Scripted(
                        Verdict.class,
                        result(Map.of("passed", false)),
                        result(Map.of("passed", true)));
        var engine = engine(new SopStep("Write", "Draft", writer, reviewer));
        StepVerifier.create(engine.streamEvents(request, context).take(2))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "pending"))
                .verifyComplete();
        assertEquals(1, writer.inputs.size());
        var newTask = new SopInput.Messages(List.of(new UserMessage("Write a poem")));
        StepVerifier.create(engine.streamEvents(newTask, context))
                .verifyError(IllegalStateException.class);
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 2))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
    }

    @Test
    void aPausedAttemptWithNoInitialMessagesCannotTakeANewRequest() {
        var start = new AgentStartEvent("report", "reply", "writer");
        var paused = new AssistantMessage("").withGenerateReason(GenerateReason.HOST_PAUSED);
        var writer = new Scripted(Handover.class, handover("draft"));
        writer.replies.addFirst(Flux.just(start, new AgentResultEvent(paused)));
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", writer)));
        var engine = new SopEngine(sop);
        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 1))
                .expectNext(start)
                .assertNext(ended("Write", "pending"))
                .verifyComplete();

        var restored = new SopEngine(sop, snapshot(engine));
        StepVerifier.create(restored.streamEvents(request, context))
                .verifyError(IllegalStateException.class);
        assertTrue(restored.state().inputs().isEmpty());
        assertEquals(1, writer.inputs.size());
        StepVerifier.create(restored.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
        assertEquals(new SopInput.Messages(List.of()), writer.inputs.get(1));
    }

    @Test
    void confirmationGoesOnlyToTheWaitingVerifierThenTheWalkContinues() {
        var call = new ToolUseBlock("id", "lookup", Map.of());
        var ask = new RequireUserConfirmEvent("reply", List.of(call));
        var first = new Scripted(Handover.class, handover("data"));
        var writer = new Scripted(Handover.class, handover("draft"));
        var reviewer = new Scripted(Verdict.class, ask, result(Map.of("passed", true)));
        var publisher = new Scripted(Handover.class, handover("complete"));
        var engine =
                engine(
                        new SopStep("Gather", "Collect data", first),
                        new SopStep("Write", "Draft", writer, reviewer),
                        new SopStep("Publish", "Publish it", publisher));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Gather", 1))
                .assertNext(ended("Gather", "completed"))
                .assertNext(started("Write", 1))
                .expectNext(ask)
                .assertNext(ended("Write", "awaiting"))
                .verifyComplete();
        assertEquals(AWAITING, engine.phase());
        assertTrue(publisher.inputs.isEmpty());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        StepVerifier.create(engine.streamEvents(request, context))
                .verifyError(IllegalStateException.class);
        assertEquals(1, reviewer.inputs.size());
        var answer =
                new SopInput.Confirmations(
                        ask.getReplyId(), List.of(new ConfirmResult(true, call)));
        StepVerifier.create(engine.streamEvents(answer, context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .assertNext(started("Publish", 1))
                .assertNext(ended("Publish", "completed"))
                .verifyComplete();

        assertEquals(COMPLETED, engine.phase());
        assertEquals(1, first.inputs.size());
        assertEquals(1, writer.inputs.size());
        assertSame(answer, reviewer.inputs.get(1));
        assertHandover(publisher, "Write", "draft");
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(answer, context))
                .verifyError(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheParentPromptParksAndReleasesAnOpenAgentStream(boolean confirmation) {
        var call = new ToolUseBlock("id", "lookup", Map.of());
        var child = new RequireUserConfirmEvent("child", List.of(call)).withSource("helper");
        AgentEvent prompt =
                confirmation
                        ? new RequireUserConfirmEvent("reply", List.of(call))
                        : new RequireExternalExecutionEvent("reply", List.of(call));
        var source = PublisherProbe.of(Flux.just(child, prompt).concatWith(Flux.never()));
        var writer = new Scripted(Handover.class, handover("draft"));
        writer.replies.addFirst(source.flux());
        var engine = engine(new SopStep("Write", "Draft", writer));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .expectNext(child, prompt)
                .assertNext(ended("Write", "awaiting"))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
        source.assertWasCancelled();
        var progress = engine.state().steps().get(0);
        assertEquals("reply", progress.getPendingReply().replyId());
        assertTrue(progress.getVerifications().isEmpty());

        SopInput reply =
                confirmation
                        ? new SopInput.Confirmations(
                                "reply", List.of(new ConfirmResult(true, call)))
                        : new SopInput.ExternalResults(
                                "reply",
                                List.of(
                                        ToolResultBlock.success("OK")
                                                .withIdAndName("id", "lookup")));
        StepVerifier.create(engine.streamEvents(reply, context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
        assertSame(reply, writer.inputs.get(1));
        assertNull(progress.getPendingReply());
    }

    @Test
    void aRestoredExecutorGetsOnlyTheExternalResultAndTheVerifierGetsTheOriginalTask() {
        var ask =
                new RequireExternalExecutionEvent(
                        "reply", List.of(new ToolUseBlock("id", "lookup", Map.of())));
        var writer = new Scripted(Handover.class, ask);
        var engine = engine(new SopStep("Write", "Draft", writer, new Scripted(Verdict.class)));
        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .expectNext(ask)
                .assertNext(ended("Write", "awaiting"))
                .verifyComplete();
        assertEquals(AWAITING, engine.phase());
        assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());

        var resumed = new Scripted(Handover.class, handover("draft"));
        var reviewer = new Scripted(Verdict.class, result(Map.of("passed", true)));
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", resumed, reviewer)));
        var restored = new SopEngine(sop, snapshot(engine));
        assertEquals(engine.state(), restored.state());
        var reply =
                new SopInput.ExternalResults(
                        ask.getReplyId(),
                        List.of(ToolResultBlock.success("OK").withIdAndName("id", "lookup")));
        StepVerifier.create(restored.streamEvents(reply, context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
        assertEquals(COMPLETED, restored.phase());
        assertEquals(List.of(reply), resumed.inputs);
        var given = reviewer.given();
        assertEquals(3, given.size());
        assertEquals(request.messages(), given.subList(0, 2));
        assertEquals(
                List.of(text("<submission>"), text("draft"), text("</submission>")),
                given.get(2).getContent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptingAParkedAttemptAbandonsItWithoutChargingOrRetrying(boolean inReview) {
        var ask =
                new RequireUserConfirmEvent(
                        "reply", List.of(new ToolUseBlock("id", "lookup", Map.of())));
        var writer = new Scripted(Handover.class, handover("fresh"));
        var reviewer = new Scripted(Verdict.class, result(Map.of("passed", true)));
        var waiting = inReview ? reviewer : writer;
        waiting.replies.addFirst(Flux.empty());
        waiting.replies.addFirst(Flux.just(ask));
        if (inReview) writer.replies.addFirst(Flux.just(handover("abandoned")));
        var engine = engine(new SopStep("Write", "Draft", writer, reviewer, 1));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .expectNext(ask)
                .assertNext(ended("Write", "awaiting"))
                .verifyComplete();
        StepVerifier.create(engine.streamEvents(new SopInput.Interrupt(), context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "pending"))
                .verifyComplete();
        assertEquals(2, waiting.inputs.size());
        assertInstanceOf(SopInput.Interrupt.class, waiting.inputs.get(1));
        var draft = engine.state().steps().get(0);
        assertEquals(PENDING, draft.getPhase());
        assertNull(draft.getSubmission());
        assertTrue(draft.getVerifications().isEmpty());
        assertEquals(request.messages(), draft.getGiven());

        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
        assertEquals(List.of(text("fresh")), draft.getSubmission());
        assertEquals(1, draft.getVerifications().size());
    }

    @Test
    void anAbandonedRunStillBelongsToItsOriginalSessionAfterReload() {
        var call = new ToolUseBlock("id", "lookup", Map.of());
        var writer =
                new Scripted(Handover.class, new RequireUserConfirmEvent("reply", List.of(call)));
        writer.replies.add(Flux.empty());
        writer.replies.add(Flux.just(handover("fresh")));
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", writer)));
        var engine = new SopEngine(sop);
        StepVerifier.create(engine.streamEvents(request, context).then()).verifyComplete();
        StepVerifier.create(engine.streamEvents(new SopInput.Interrupt(), context).then())
                .verifyComplete();
        assertEquals(PENDING, engine.phase());
        assertNull(engine.state().steps().get(0).getPendingReply());

        var restored = new SopEngine(sop, snapshot(engine));
        for (var other :
                List.of(
                        RuntimeContext.builder(context).userId("bob").build(),
                        RuntimeContext.builder(context).sessionId("other").build(),
                        RuntimeContext.builder(context).threadId("other").build())) {
            StepVerifier.create(engine.streamEvents(other))
                    .verifyError(IllegalStateException.class);
            StepVerifier.create(restored.streamEvents(other))
                    .verifyError(IllegalStateException.class);
        }
        assertEquals(2, writer.inputs.size());
        StepVerifier.create(restored.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
        assertEquals(request.messages(), writer.given());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnboundStateCannotAcquireAnotherSessionsDraft(boolean legacy) {
        var writer = new Scripted(Handover.class, handover("private draft"));
        var reviewer = new Scripted(Verdict.class);
        var reviewing = new CustomEvent("reviewing");
        reviewer.replies.add(Flux.<AgentEvent>just(reviewing).concatWith(Flux.never()));
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", writer, reviewer)));
        var waiting = new SopStepRunState();
        waiting.setPhase(AWAITING);
        var old = new SopRunState(List.of(), List.of(waiting));
        var engine = new SopEngine(sop, legacy ? old : null);
        var unbound = new ArrayList<SopRunState>();
        unbound.add(engine.state());
        var reply =
                new SopInput.ExternalResults(
                        "reply",
                        List.of(ToolResultBlock.success("OK").withIdAndName("id", "lookup")));

        StepVerifier.create(engine.streamEvents(legacy ? reply : request, context))
                .assertNext(
                        event -> {
                            started("Write", 1).accept(event);
                            if (legacy) unbound.add(engine.state());
                        })
                .expectNext(reviewing)
                .thenCancel()
                .verify();
        assertEquals(List.of(text("private draft")), engine.state().steps().get(0).getSubmission());
        var other = RuntimeContext.builder(context).userId("bob").build();
        StepVerifier.create(new SopEngine(sop, snapshot(engine)).streamEvents(other))
                .verifyError(IllegalStateException.class);

        var codec = JsonUtils.getJsonCodec();
        for (var captured : unbound) {
            var saved = codec.fromJson(codec.toJson(captured), SopRunState.class);
            assertNull(saved.owner());
            assertTrue(saved.inputs().isEmpty());
            assertTrue(saved.steps().get(0).getGiven().isEmpty());
            assertNull(saved.steps().get(0).getSubmission());
        }
    }

    @Test
    void refusesAnInFlightSnapshotWithoutReplayingTheStep() {
        var writer = new Scripted(Handover.class);
        var writing = new CustomEvent("writing");
        writer.replies.add(Flux.<AgentEvent>just(writing).concatWith(Flux.never()));
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", writer)));
        var engine = new SopEngine(sop);

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .expectNext(writing)
                .then(
                        () -> {
                            var saved = snapshot(engine);
                            assertEquals(RUNNING, saved.steps().get(0).getPhase());
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> new SopEngine(sop, saved));
                        })
                .thenCancel()
                .verify();
        assertEquals(1, writer.inputs.size());
        assertEquals(PENDING, engine.phase());
    }

    @Test
    void anInvalidReplyCannotClaimAnOlderWaitingRun() {
        var writer = new Scripted(Handover.class);
        writer.replies.add(Flux.empty());
        var sop = new Sop("report", List.of(new SopStep("Write", "Draft", writer)));
        var waiting = new SopStepRunState();
        waiting.setPhase(AWAITING);
        var saved = new SopRunState("old", request.messages(), List.of(waiting), "then");
        var codec = JsonUtils.getJsonCodec();
        var engine = new SopEngine(sop, codec.fromJson(codec.toJson(saved), SopRunState.class));
        var other = RuntimeContext.builder(context).userId("bob").build();

        StepVerifier.create(engine.streamEvents(other)).verifyComplete();
        StepVerifier.create(engine.streamEvents(new SopInput.Interrupt(), other).then())
                .verifyError(IllegalStateException.class);
        assertEquals(saved, engine.state());
        StepVerifier.create(engine.streamEvents(new SopInput.Interrupt("reply"), context).then())
                .verifyComplete();
        assertEquals(PENDING, engine.phase());
        StepVerifier.create(engine.streamEvents(other)).verifyError(IllegalStateException.class);
    }

    @Test
    void aCustomStepWithoutAVerdictDoesNotLoopOrConsumeAnAttempt() {
        var wait =
                new SopStepBase("Wait", "Wait for data") {
                    @Override
                    public Flux<AgentEvent> streamEvents(
                            SopInput input, SopStepRunState state, RuntimeContext ctx) {
                        return Flux.empty();
                    }
                };
        var engine = engine(wait);
        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Wait", 1))
                .assertNext(ended("Wait", "pending"))
                .verifyComplete();
        assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
    }

    @Test
    void anExplicitFailureStopsThisAndSubsequentWalks() {
        var failed = new CustomEvent("abandoned");
        var stop =
                new SopStepBase("Stop", "End this run") {
                    @Override
                    public Flux<AgentEvent> streamEvents(
                            SopInput input, SopStepRunState state, RuntimeContext ctx) {
                        assertSame(context, ctx);
                        assertEquals(request, input);
                        assertEquals(request.messages(), state.getGiven());
                        state.setPhase(FAILED);
                        return Flux.just(failed);
                    }
                };
        var next = new Scripted(Handover.class);
        var engine = engine(stop, new SopStep("Publish", "Publish it", next));
        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Stop", 1))
                .expectNext(failed)
                .assertNext(ended("Stop", "failed"))
                .verifyComplete();
        assertEquals(FAILED, engine.phase());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        assertTrue(next.inputs.isEmpty());
    }

    @Test
    void retryingAFailedReviewKeepsTheExactHandoverWithoutRepeatingTheWork() {
        var failure = new IllegalStateException("Review failed");
        var source = new Scripted(Handover.class, handover("notes"));
        var writer = new Scripted(Handover.class, handover("draft"));
        var reviewer = new Scripted(Verdict.class, result(Map.of("passed", true)));
        reviewer.replies.addFirst(Flux.error(failure));
        var engine =
                engine(
                        new SopStep("Read", "Read the sources", source),
                        new SopStep("Write", "Draft the report", writer, reviewer));
        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Read", 1))
                .assertNext(ended("Read", "completed"))
                .assertNext(started("Write", 1))
                .expectErrorMatches(error -> error == failure)
                .verify();

        var draft = engine.state().steps().get(1);
        assertEquals(PENDING, draft.getPhase());
        assertEquals(List.of(text("draft")), draft.getSubmission());
        var different = new SopInput.Messages(List.of(new UserMessage("Unrelated task")));
        StepVerifier.create(engine.streamEvents(different, context))
                .verifyError(IllegalStateException.class);
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();

        assertEquals(COMPLETED, engine.phase());
        assertEquals(1, source.inputs.size());
        assertEquals(1, writer.inputs.size());
        assertEquals(2, reviewer.inputs.size());
        assertEquals(writer.given().get(0), reviewer.given().get(0));
    }

    @Test
    void concurrentSubscriptionsCannotStealWorkAndCancellationReleasesTheRun() {
        var source = TestPublisher.<AgentEvent>create();
        var writer = new Scripted(Handover.class, handover("revised"));
        writer.replies.addFirst(source.flux());
        var publisher = new Scripted(Handover.class, handover("published"));
        var engine =
                engine(
                        new SopStep("Write", "Draft", writer),
                        new SopStep("Publish", "Publish it", publisher));
        var stream = engine.streamEvents(request, context);
        assertTrue(engine.state().inputs().isEmpty());
        assertTrue(writer.inputs.isEmpty());

        StepVerifier.create(stream)
                .assertNext(started("Write", 1))
                .then(
                        () ->
                                StepVerifier.create(engine.streamEvents(context))
                                        .verifyError(IllegalStateException.class))
                .thenCancel()
                .verify();
        source.assertCancelled();
        assertTrue(publisher.inputs.isEmpty());
        assertEquals(PENDING, engine.state().steps().get(0).getPhase());

        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .assertNext(started("Publish", 1))
                .assertNext(ended("Publish", "completed"))
                .verifyComplete();
        assertEquals(COMPLETED, engine.phase());
        assertHandover(publisher, "Write", "revised");
    }

    @Test
    void interruptAtStepStartLeavesTheAttemptUnspent() {
        var writer = new Scripted(Handover.class, handover("draft"));
        var engine = engine(new SopStep("Write", "Draft", writer, null, 1));
        var stop = new SopInput.Interrupt();
        var other = RuntimeContext.builder(context).userId("bob").build();

        StepVerifier.create(
                        engine.streamEvents(request, context)
                                .doOnNext(
                                        event -> {
                                            if (event instanceof CustomEvent step
                                                    && "SOP_STEP_STARTED".equals(step.getName())) {
                                                StepVerifier.create(
                                                                engine.streamEvents(stop, other))
                                                        .verifyError(IllegalStateException.class);
                                                StepVerifier.create(
                                                                engine.streamEvents(stop, context))
                                                        .verifyComplete();
                                            }
                                        }))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "pending"))
                .verifyComplete();
        assertTrue(writer.inputs.isEmpty());
        assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());

        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Write", 1))
                .assertNext(ended("Write", "completed"))
                .verifyComplete();
    }

    @Test
    void onlyTheActiveSessionCanInterruptTheCurrentStep() {
        var source = TestPublisher.<AgentEvent>create();
        var writer = new Scripted(Handover.class);
        writer.replies.add(source.flux());
        writer.replies.add(Flux.empty());
        var publisher = new Scripted(Handover.class);
        var engine =
                engine(
                        new SopStep("Write", "Draft", writer),
                        new SopStep("Publish", "Publish it", publisher));
        var stop = new SopInput.Interrupt();
        var other = RuntimeContext.builder(context).userId("bob").build();

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Write", 1))
                .then(
                        () ->
                                StepVerifier.create(engine.streamEvents(stop, other))
                                        .verifyError(IllegalStateException.class))
                .then(
                        () ->
                                StepVerifier.create(engine.streamEvents(stop, context))
                                        .verifyComplete())
                .then(
                        () ->
                                source.emit(
                                        new AgentResultEvent(
                                                new AssistantMessage("Stopped")
                                                        .withGenerateReason(
                                                                GenerateReason.INTERRUPTED))))
                .assertNext(ended("Write", "pending"))
                .verifyComplete();
        assertSame(stop, writer.inputs.get(1));
        assertEquals(PENDING, engine.phase());
        assertTrue(publisher.inputs.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptStopsTheWalkEvenIfACustomStepFinishesLate(boolean passed) {
        var source = TestPublisher.<AgentEvent>create();
        var collect =
                new SopStepBase("Collect", "Read the data") {
                    @Override
                    public Flux<AgentEvent> streamEvents(
                            SopInput input, SopStepRunState state, RuntimeContext ctx) {
                        if (input instanceof SopInput.Interrupt) return Flux.empty();
                        state.setPhase(RUNNING);
                        return source.flux().doOnComplete(() -> record(state, passed, "", ""));
                    }
                };
        var publisher = new Scripted(Handover.class, handover("published"));
        var engine = engine(collect, new SopStep("Publish", "Publish it", publisher));

        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("Collect", 1))
                .then(
                        () ->
                                StepVerifier.create(
                                                engine.streamEvents(
                                                        new SopInput.Interrupt(), context))
                                        .verifyComplete())
                .then(source::complete)
                .assertNext(ended("Collect", passed ? "completed" : "pending"))
                .verifyComplete();
        assertTrue(publisher.inputs.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unfinishedCustomStepsRemainRunnableAfterCancellationOrError(boolean cancel) {
        var source = TestPublisher.<AgentEvent>create();
        var attempts = new ArrayDeque<>(List.of(source.flux(), Flux.<AgentEvent>empty()));
        var custom =
                new SopStepBase("Collect", "Read the data") {
                    @Override
                    public Flux<AgentEvent> streamEvents(
                            SopInput input, SopStepRunState state, RuntimeContext ctx) {
                        state.setPhase(RUNNING);
                        return attempts.remove().doOnComplete(() -> record(state, true, "", ""));
                    }
                };
        var engine = engine(custom);
        var drive = engine.streamEvents(request, context);
        if (cancel) {
            StepVerifier.create(drive)
                    .assertNext(started("Collect", 1))
                    .then(() -> assertEquals(RUNNING, engine.phase()))
                    .thenCancel()
                    .verify();
            source.assertCancelled();
        } else {
            StepVerifier.create(drive)
                    .assertNext(started("Collect", 1))
                    .then(() -> source.error(new IllegalStateException("offline")))
                    .verifyError(IllegalStateException.class);
        }
        assertEquals(PENDING, engine.phase());
        assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
        StepVerifier.create(engine.streamEvents(context))
                .assertNext(started("Collect", 1))
                .assertNext(ended("Collect", "completed"))
                .verifyComplete();
        assertEquals(COMPLETED, engine.phase());
    }

    @Test
    void restoringProgressKeepsCustomFieldsAndHandsOffContentBlocksWithoutReplaying() {
        var attachment =
                DataBlock.builder()
                        .source(Base64Source.builder().mediaType("text/plain").data("b2s=").build())
                        .build();
        var collect =
                new SopStepBase("A & \"B\"", "Collect data") {
                    @Override
                    public Class<NoteState> stateType() {
                        return NoteState.class;
                    }

                    @Override
                    public Flux<AgentEvent> streamEvents(
                            SopInput input, SopStepRunState progress, RuntimeContext ctx) {
                        var notes = assertInstanceOf(NoteState.class, progress);
                        assertNull(notes.note);
                        notes.note = "private";
                        notes.setSubmission(List.of(text("public"), attachment));
                        record(notes, true, "", "");
                        return Flux.empty();
                    }
                };
        var publisher = new Scripted(Handover.class, handover("published"));
        publisher.replies.addFirst(Flux.error(new IllegalStateException("offline")));
        var sop =
                new Sop("sales", List.of(collect, new SopStep("Publish", "Publish it", publisher)));
        var engine = new SopEngine(sop);
        StepVerifier.create(engine.streamEvents(request, context))
                .assertNext(started("A & \"B\"", 1))
                .assertNext(ended("A & \"B\"", "completed"))
                .assertNext(started("Publish", 1))
                .verifyError(IllegalStateException.class);
        var stored = snapshot(engine);
        var restored = new SopEngine(sop, stored);
        assertEquals(engine.state(), restored.state());
        assertEquals(
                "private", assertInstanceOf(NoteState.class, restored.state().steps().get(0)).note);

        StepVerifier.create(restored.streamEvents(context))
                .assertNext(started("Publish", 1))
                .assertNext(ended("Publish", "completed"))
                .verifyComplete();
        assertEquals(COMPLETED, restored.phase());
        assertEquals(PENDING, stored.steps().get(1).getPhase());
        assertEquals(
                List.of(
                        text("<handover from=\"A &amp; &quot;B&quot;\">"),
                        text("public"),
                        attachment,
                        text("</handover>")),
                publisher.given().get(0).getContent());
    }

    @Test
    void refusesRestoredProgressWithADifferentStepCount() {
        var sop =
                new Sop(
                        "report",
                        List.of(new SopStep("Draft", "Write", new Scripted(Handover.class))));
        var stored =
                new SopRunState(List.of(), List.of(new SopStepRunState(), new SopStepRunState()));
        assertThrows(IllegalArgumentException.class, () -> new SopEngine(sop, stored));
    }

    static class NoteState extends SopStepRunState {
        public String note;
    }

    private static SopEngine engine(SopStepBase... steps) {
        return new SopEngine(new Sop("report", List.of(steps)));
    }

    private static SopRunState snapshot(SopEngine engine) {
        var codec = JsonUtils.getJsonCodec();
        return codec.fromJson(codec.toJson(engine.state()), SopRunState.class);
    }

    private static Consumer<AgentEvent> started(String step, int attempt) {
        return lifecycle("SOP_STEP_STARTED", Map.of("step", step, "attempt", attempt));
    }

    private static Consumer<AgentEvent> ended(String step, String phase) {
        return lifecycle("SOP_STEP_ENDED", Map.of("step", step, "phase", phase));
    }

    private static Consumer<AgentEvent> lifecycle(String name, Map<String, Object> value) {
        return event -> {
            var marker = assertInstanceOf(CustomEvent.class, event);
            assertEquals(name, marker.getName());
            assertEquals(value, marker.getValue());
        };
    }

    private static void assertHandover(Scripted agent, String from, String value) {
        List<Msg> given = agent.given();
        assertEquals(1, given.size());
        assertEquals("sop", given.get(0).getName());
        assertEquals(
                List.of(text("<handover from=\"" + from + "\">"), text(value), text("</handover>")),
                given.get(0).getContent());
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }

    private static AgentResultEvent handover(String value) {
        return result(Map.of("handover", value));
    }

    private static AgentResultEvent result(Map<String, Object> output) {
        return new AgentResultEvent(
                AssistantMessage.builder()
                        .metadata(Map.of(MessageMetadataKeys.STRUCTURED_OUTPUT, output))
                        .build());
    }

    private final class Scripted implements SopAgent {
        final Class<?> schema;
        final List<SopInput> inputs = new ArrayList<>();
        final ArrayDeque<Flux<AgentEvent>> replies = new ArrayDeque<>();

        Scripted(Class<?> schema, AgentEvent... results) {
            this.schema = schema;
            for (var result : results) {
                replies.add(Flux.just(result));
            }
        }

        List<Msg> given() {
            var messages =
                    assertInstanceOf(SopInput.Messages.class, inputs.get(inputs.size() - 1))
                            .messages();
            return messages.subList(1, messages.size());
        }

        @Override
        public String getName() {
            return schema == Verdict.class ? "reviewer" : "writer";
        }

        @Override
        public Flux<AgentEvent> streamEvents(SopInput input, Class<?> type, RuntimeContext ctx) {
            assertSame(context, ctx);
            assertSame(schema, type);
            inputs.add(input);
            return replies.remove();
        }

        @Override
        public Flux<AgentEvent> streamEvents(SopInput input, JsonNode type, RuntimeContext ctx) {
            throw new AssertionError("Expected a typed SOP result");
        }
    }
}
