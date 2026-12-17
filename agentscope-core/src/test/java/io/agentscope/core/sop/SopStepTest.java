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
import static io.agentscope.core.sop.state.SopPhase.PENDING;
import static io.agentscope.core.sop.state.SopPhase.RUNNING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopStepRunState;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.PublisherProbe;
import reactor.test.publisher.TestPublisher;

class SopStepTest {

    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final SopInput.Messages input =
            new SopInput.Messages(
                    List.of(new UserMessage("Summarize sales"), new UserMessage("Use EUR")));
    private final SopStepRunState state = new SopStepRunState();
    private final SopAgent writer = mock(SopAgent.class);
    private final SopAgent reviewer = mock(SopAgent.class);
    private final SopStep step = new SopStep("Report", "Check the totals", writer, reviewer, 2);

    @Test
    void acceptsWithoutAReviewerAndStreamsProgressOnlyOnce() {
        var unreviewed = new SopStep("Report", "Check the totals", writer);
        var delta = new TextBlockDeltaEvent("reply", "text", "working");
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(delta, handover("draft")));

        var stream = unreviewed.streamEvents(input, state, context);
        verifyNoInteractions(writer);
        assertEquals(PENDING, state.getPhase());
        StepVerifier.create(stream)
                .assertNext(
                        event -> {
                            assertEquals(delta, event);
                            assertEquals(RUNNING, state.getPhase());
                        })
                .verifyComplete();

        assertEquals(COMPLETED, state.getPhase());
        assertEquals(input.messages(), state.getGiven());
        assertEquals(List.of(text("draft")), state.getSubmission());
        assertEquals(1, state.getVerifications().size());
        var accepted = state.getVerifications().get(0);
        assertTrue(accepted.passed());
        assertEquals("", accepted.verifier());
        assertEquals("", accepted.message());
        StepVerifier.create(stream).verifyError(IllegalStateException.class);
        verify(writer).streamEvents(any(), eq(Handover.class), same(context));
    }

    @Test
    void refusalKeepsTheCritiqueForTheNextExplicitAttempt() {
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")))
                .thenReturn(Flux.just(handover("revision")));
        when(reviewer.getName()).thenReturn("editor");
        when(reviewer.streamEvents(any(), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(result(Map.of("passed", false, "message", "Add currency"))))
                .thenReturn(Flux.just(result(Map.of("passed", true, "message", "Approved"))));

        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();

        assertEquals(PENDING, state.getPhase());
        assertNull(state.getSubmission());
        assertEquals(1, state.getVerifications().size());
        var rejection = state.getVerifications().get(0);
        assertFalse(rejection.passed());
        assertEquals("editor", rejection.verifier());
        assertEquals("Add currency", rejection.message());
        var question = ArgumentCaptor.forClass(SopInput.Messages.class);
        verify(reviewer).streamEvents(question.capture(), eq(Verdict.class), same(context));
        List<Msg> review = question.getValue().messages();
        assertTrue(review.get(0).getTextContent().contains("Check the totals"));
        assertEquals(input.messages(), review.subList(1, 3));
        assertEquals(
                List.of(text("<submission>"), text("draft"), text("</submission>")),
                review.get(3).getContent());

        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();

        var tasks = ArgumentCaptor.forClass(SopInput.Messages.class);
        verify(writer, times(2)).streamEvents(tasks.capture(), eq(Handover.class), same(context));
        var second = tasks.getValue().messages();
        String brief = second.get(0).getTextContent();
        assertTrue(brief.startsWith("<system-reminder>"));
        assertTrue(brief.contains("Report"));
        assertTrue(brief.contains("Check the totals"));
        assertTrue(brief.contains("Add currency"));
        assertTrue(brief.contains("attempt 2 of 2"));
        assertEquals(input.messages(), second.subList(1, second.size()));
        assertEquals(COMPLETED, state.getPhase());
        assertEquals(List.of(text("revision")), state.getSubmission());
        assertEquals(2, state.getVerifications().size());
        assertEquals(rejection, state.getVerifications().get(0));
        assertEquals("Approved", state.getVerifications().get(1).message());
    }

    @Test
    void plainTextCannotStandInForAHandover() {
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(new AgentResultEvent(new AssistantMessage("draft"))));
        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        verifyNoInteractions(reviewer);
        assertMissingResult("handover");
    }

    @Test
    void missingVerdictCannotApproveTheDraft() {
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.streamEvents(any(), eq(Verdict.class), same(context)))
                .thenReturn(Flux.empty());
        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        assertMissingResult("verdict");
    }

    private void assertMissingResult(String missing) {
        assertEquals(PENDING, state.getPhase());
        assertNull(state.getSubmission());
        assertEquals(1, state.getVerifications().size());
        var failure = state.getVerifications().get(0);
        assertFalse(failure.passed());
        assertEquals("sop", failure.verifier());
        assertTrue(failure.message().contains(missing));
    }

    @Test
    void aFailedReviewCanContinueWithTheOriginalSubmission() {
        var failure = new IllegalStateException("review unavailable");
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.streamEvents(any(), eq(Verdict.class), same(context)))
                .thenReturn(
                        Flux.just(result(Map.of("passed", true))).concatWith(Flux.error(failure)))
                .thenReturn(Flux.just(result(Map.of("passed", true))));
        StepVerifier.create(step.streamEvents(input, state, context))
                .expectErrorMatches(error -> error == failure)
                .verify();
        assertEquals(PENDING, state.getPhase());
        assertTrue(state.getVerifications().isEmpty());
        assertEquals(List.of(text("draft")), state.getSubmission());
        var differentTask = new SopInput.Messages(List.of(new UserMessage("Translate the report")));
        StepVerifier.create(step.streamEvents(differentTask, state, context))
                .verifyError(IllegalStateException.class);
        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        assertEquals(COMPLETED, state.getPhase());
        verify(writer).streamEvents(any(), eq(Handover.class), same(context));
    }

    @Test
    void cancellationStopsTheExecutorWithoutRecordingAVerdict() {
        PublisherProbe<AgentEvent> probe = PublisherProbe.of(Flux.never());
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(probe.flux());
        StepVerifier.create(step.streamEvents(input, state, context))
                .then(() -> assertEquals(RUNNING, state.getPhase()))
                .thenCancel()
                .verify();
        probe.assertWasCancelled();
        assertEquals(PENDING, state.getPhase());
        assertTrue(state.getVerifications().isEmpty());
        verifyNoInteractions(reviewer);
    }

    @Test
    void cancelledReviewCannotOverwriteTheNextVerdict() throws Exception {
        var first = TestPublisher.<AgentEvent>create();
        var settling = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.streamEvents(any(), eq(Verdict.class), same(context)))
                .thenReturn(first.flux())
                .thenReturn(Flux.just(result(Map.of("passed", true))));
        when(reviewer.getName())
                .thenAnswer(
                        ignored -> {
                            // Hold the first verdict just before it would be recorded.
                            settling.countDown();
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                            return "first";
                        })
                .thenReturn("second");

        var engine = new SopEngine(new Sop("report", List.of(step)));
        var subscription = engine.streamEvents(input, context).subscribe();
        var stale = CompletableFuture.runAsync(() -> first.emit(result(Map.of("passed", false))));
        try {
            assertTrue(settling.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertEquals(PENDING, engine.phase());
            StepVerifier.create(engine.streamEvents(context).then())
                    .expectComplete()
                    .verify(Duration.ofSeconds(5));
            assertEquals(COMPLETED, engine.phase());
        } finally {
            release.countDown();
            subscription.dispose();
            stale.get(5, TimeUnit.SECONDS);
        }

        var progress = engine.state().steps().get(0);
        assertEquals(COMPLETED, progress.getPhase());
        assertEquals(List.of(text("draft")), progress.getSubmission());
        assertEquals(1, progress.getVerifications().size());
        assertTrue(progress.getVerifications().get(0).passed());
        assertEquals("second", progress.getVerifications().get(0).verifier());
        verify(writer).streamEvents(any(), eq(Handover.class), same(context));
    }

    @Test
    void anInterruptedReviewDoesNotChargeAnAttempt() {
        var progress = new TextBlockDeltaEvent("review", "text", "checking");
        var interrupt = new SopInput.Interrupt();
        var stopped =
                new AssistantMessage("Stopped").withGenerateReason(GenerateReason.INTERRUPTED);
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.streamEvents(any(SopInput.Messages.class), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(progress, new AgentResultEvent(stopped)));
        when(reviewer.streamEvents(same(interrupt), eq(Verdict.class), same(context)))
                .thenReturn(Flux.empty());

        StepVerifier.create(
                        step.streamEvents(input, state, context)
                                .concatMap(event -> step.streamEvents(interrupt, state, context)))
                .verifyComplete();
        verify(reviewer).streamEvents(same(interrupt), eq(Verdict.class), same(context));
        assertEquals(PENDING, state.getPhase());
        assertNull(state.getSubmission());
        assertTrue(state.getVerifications().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(
            value = GenerateReason.class,
            names = {
                "MIDDLEWARE_STOP_REQUESTED",
                "REASONING_STOP_REQUESTED",
                "ACTING_STOP_REQUESTED",
                "ALL_TOOLS_DENIED"
            })
    void aStoppedReviewKeepsTheDraftForExplicitResume(GenerateReason reason) {
        var stop = new AssistantMessage("Stopped").withGenerateReason(reason);
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.getName()).thenReturn("editor");
        when(reviewer.streamEvents(any(), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(new AgentResultEvent(stop)))
                .thenReturn(Flux.just(result(Map.of("passed", true))));

        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        assertEquals(PENDING, state.getPhase());
        assertEquals(List.of(text("draft")), state.getSubmission());
        assertTrue(state.getVerifications().isEmpty());

        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        assertEquals(COMPLETED, state.getPhase());
        verify(writer).streamEvents(any(), eq(Handover.class), same(context));
    }

    @Test
    void aStopRequestDoesNotTurnIntoAMissingHandover() {
        var stop = new RequestStopEvent("Stop before review");
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(stop));
        StepVerifier.create(step.streamEvents(input, state, context))
                .expectNext(stop)
                .verifyComplete();
        assertEquals(PENDING, state.getPhase());
        assertTrue(state.getVerifications().isEmpty());
        verifyNoInteractions(reviewer);
    }

    @Test
    void aConsumedReplyFromAnOlderSnapshotIsNotRequestedAgainAfterReviewFailure() {
        // Snapshots saved before request tracking have a phase and a submission but no reply ID.
        state.setPhase(AWAITING);
        state.setGiven(input.messages());
        state.setSubmission(List.of(text("draft")));
        var reply =
                new SopInput.ExternalResults(
                        "id",
                        List.of(ToolResultBlock.success("OK").withIdAndName("call", "lookup")));
        var accepted = new ExternalExecutionResultEvent(reply.replyId(), reply.results());
        when(reviewer.streamEvents(same(reply), eq(Verdict.class), same(context)))
                .thenReturn(
                        Flux.<AgentEvent>just(accepted)
                                .concatWith(Flux.error(new IllegalStateException("offline"))));
        when(reviewer.streamEvents(any(SopInput.Messages.class), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(result(Map.of("passed", true))));

        StepVerifier.create(step.streamEvents(reply, state, context))
                .expectNext(accepted)
                .verifyErrorMessage("offline");
        assertEquals(PENDING, state.getPhase());
        assertTrue(state.getVerifications().isEmpty());
        StepVerifier.create(step.streamEvents(reply, state, context))
                .verifyError(IllegalStateException.class);
        StepVerifier.create(step.streamEvents(input, state, context)).verifyComplete();
        verifyNoInteractions(writer);
        assertEquals(COMPLETED, state.getPhase());
    }

    @Test
    void aVerifierToolRequestIsNotARefusal() {
        var request =
                new RequireExternalExecutionEvent(
                        "reply", List.of(new ToolUseBlock("id", "lookup", Map.of())));
        var reply =
                new SopInput.ExternalResults(
                        "reply",
                        List.of(ToolResultBlock.success("OK").withIdAndName("id", "lookup")));
        when(writer.streamEvents(any(), eq(Handover.class), same(context)))
                .thenReturn(Flux.just(handover("draft")));
        when(reviewer.streamEvents(any(SopInput.Messages.class), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(request));
        when(reviewer.streamEvents(same(reply), eq(Verdict.class), same(context)))
                .thenReturn(Flux.just(result(Map.of("passed", true))));

        StepVerifier.create(step.streamEvents(input, state, context))
                .expectNext(request)
                .verifyComplete();
        assertEquals(AWAITING, state.getPhase());
        assertTrue(state.getVerifications().isEmpty());
        assertEquals(List.of(text("draft")), state.getSubmission());
        var wrongKind =
                new SopInput.Confirmations(
                        "reply", List.of(new ConfirmResult(true, request.getToolCalls().get(0))));
        StepVerifier.create(step.streamEvents(wrongKind, state, context))
                .verifyError(IllegalStateException.class);
        StepVerifier.create(step.streamEvents(new SopInput.Interrupt("stale"), state, context))
                .verifyError(IllegalStateException.class);
        assertEquals(AWAITING, state.getPhase());
        assertEquals("reply", state.getPendingReply().replyId());
        StepVerifier.create(step.streamEvents(reply, state, context)).verifyComplete();
        assertEquals(COMPLETED, state.getPhase());
        assertNull(state.getPendingReply());
        verify(writer).streamEvents(any(), eq(Handover.class), same(context));
    }

    private static AgentEvent handover(String value) {
        return result(Map.of("handover", value));
    }

    private static AgentEvent result(Map<String, Object> output) {
        return new AgentResultEvent(
                AssistantMessage.builder()
                        .metadata(Map.of(MessageMetadataKeys.STRUCTURED_OUTPUT, output))
                        .build());
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }
}
