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
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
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
                .then(() -> source.next(progress, handover("figures")))
                .expectNext(progress)
                .then(
                        () -> {
                            assertTrue(second.inputs.isEmpty());
                            assertTrue(third.inputs.isEmpty());
                            source.complete();
                        })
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
    void refusalStopsTheWalkUntilAnExplicitRetry() {
        var writer = new Scripted(Handover.class, handover("draft"), handover("revision"));
        var reviewer =
                new Scripted(
                        Verdict.class,
                        result(Map.of("passed", false, "message", "Include tax")),
                        result(Map.of("passed", true)));
        var publisher = new Scripted(Handover.class, handover("published"));
        var engine =
                engine(
                        new SopStep("Write", "Draft", writer, reviewer),
                        new SopStep("Publish", "Publish it", publisher));

        StepVerifier.create(engine.streamEvents(request, context)).verifyComplete();
        var draft = engine.state().steps().get(0);
        assertEquals(PENDING, draft.getPhase());
        assertNull(draft.getSubmission());
        assertEquals(1, writer.inputs.size());
        assertTrue(publisher.inputs.isEmpty());

        var newTask = new SopInput.Messages(List.of(new UserMessage("Write a poem")));
        StepVerifier.create(engine.streamEvents(newTask, context))
                .verifyError(IllegalStateException.class);
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        assertEquals(COMPLETED, engine.phase());
        assertEquals(2, writer.inputs.size());
        assertEquals(request.messages(), writer.given());
        assertEquals(2, draft.getVerifications().size());
        assertHandover(publisher, "Write", "revision");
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

        StepVerifier.create(engine.streamEvents(request, context)).expectNext(ask).verifyComplete();
        assertEquals(AWAITING, engine.phase());
        assertTrue(publisher.inputs.isEmpty());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        StepVerifier.create(engine.streamEvents(request, context))
                .verifyError(IllegalStateException.class);
        assertEquals(1, reviewer.inputs.size());
        var answer =
                new SopInput.Confirmations(
                        ask.getReplyId(), List.of(new ConfirmResult(true, call)));
        StepVerifier.create(engine.streamEvents(answer, context)).verifyComplete();

        assertEquals(COMPLETED, engine.phase());
        assertEquals(1, first.inputs.size());
        assertEquals(1, writer.inputs.size());
        assertSame(answer, reviewer.inputs.get(1));
        assertHandover(publisher, "Write", "draft");
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(answer, context))
                .verifyError(IllegalStateException.class);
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
                .expectNext(failed)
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
                .expectErrorMatches(error -> error == failure)
                .verify();

        var draft = engine.state().steps().get(1);
        assertEquals(PENDING, draft.getPhase());
        assertEquals(List.of(text("draft")), draft.getSubmission());
        var different = new SopInput.Messages(List.of(new UserMessage("Unrelated task")));
        StepVerifier.create(engine.streamEvents(different, context))
                .verifyError(IllegalStateException.class);
        assertEquals(request.messages(), engine.state().inputs());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();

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
                .then(
                        () ->
                                StepVerifier.create(engine.streamEvents(context))
                                        .verifyError(IllegalStateException.class))
                .thenCancel()
                .verify();
        source.assertCancelled();
        assertTrue(publisher.inputs.isEmpty());
        assertEquals(PENDING, engine.state().steps().get(0).getPhase());

        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
        assertEquals(COMPLETED, engine.phase());
        assertHandover(publisher, "Write", "revised");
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
                .verifyComplete();
        assertSame(stop, writer.inputs.get(1));
        assertEquals(PENDING, engine.phase());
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
                    .then(() -> assertEquals(RUNNING, engine.phase()))
                    .thenCancel()
                    .verify();
            source.assertCancelled();
        } else {
            StepVerifier.create(drive)
                    .then(() -> source.error(new IllegalStateException("offline")))
                    .verifyError(IllegalStateException.class);
        }
        assertEquals(PENDING, engine.phase());
        assertTrue(engine.state().steps().get(0).getVerifications().isEmpty());
        StepVerifier.create(engine.streamEvents(context)).verifyComplete();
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
                .verifyError(IllegalStateException.class);
        var codec = JsonUtils.getJsonCodec();
        var stored = codec.fromJson(codec.toJson(engine.state()), SopRunState.class);
        var restored = new SopEngine(sop, stored);
        assertEquals(engine.state(), restored.state());
        assertEquals(
                "private", assertInstanceOf(NoteState.class, restored.state().steps().get(0)).note);

        StepVerifier.create(restored.streamEvents(context)).verifyComplete();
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
