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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.sop.state.VerificationResult;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class SopDefinitionTest {

    @Test
    void fixesStepOrderAndExposesTheAttemptBudget() {
        TestStep draft = new TestStep("draft");
        TestStep review = new TestStep("review", 1);
        List<SopStepBase> steps = new ArrayList<>(List.of(draft, review));
        Sop sop = new Sop("report", steps, "Prepare a report");
        steps.clear();

        assertEquals("report", sop.name());
        assertEquals("Prepare a report", sop.description());
        assertEquals(List.of(draft, review), sop.steps());
        assertThrows(UnsupportedOperationException.class, () -> sop.steps().clear());
        assertEquals("", new Sop("empty", List.of()).description());
        assertEquals("draft", draft.subject());
        assertEquals("Write a draft", draft.description());
        assertEquals(3, draft.maxAttempts());
        assertEquals(1, review.maxAttempts());
        assertEquals(SopStepRunState.class, draft.stateType());
        assertThrows(IllegalArgumentException.class, () -> new TestStep("review", 0));
    }

    @Test
    void refusalClearsOnlyTheSubmissionAndAcceptanceKeepsTheRevision() {
        TestStep step = new TestStep("draft");
        SopStepRunState state = new SopStepRunState();
        List<Msg> given = List.of(new UserMessage("Write a report"));
        state.setGiven(given);
        state.setSubmission(List.of(TextBlock.builder().text("draft").build()));
        state.setPhase(AWAITING);

        step.record(state, false, "Add a chart", "editor");

        assertEquals(PENDING, state.getPhase());
        assertNull(state.getSubmission());
        assertEquals(given, state.getGiven());
        assertEquals(1, state.getVerifications().size());
        VerificationResult refusal = state.getVerifications().get(0);
        assertFalse(refusal.passed());
        assertEquals("Add a chart", refusal.message());
        assertEquals("editor", refusal.verifier());

        TextBlock revision = TextBlock.builder().text("draft with chart").build();
        state.setSubmission(List.of(revision));
        step.record(state, true, "Approved", "reviewer");

        assertEquals(COMPLETED, state.getPhase());
        assertEquals(List.of(revision), state.getSubmission());
        assertEquals(2, state.getVerifications().size());
        assertEquals(refusal, state.getVerifications().get(0));
        VerificationResult accepted = state.getVerifications().get(1);
        assertTrue(accepted.passed());
        assertEquals("Approved", accepted.message());
        assertEquals("reviewer", accepted.verifier());
    }

    @Test
    void lastRefusalLeavesTheBudgetDecisionToTheEngine() {
        TestStep step = new TestStep("review", 1);
        SopStepRunState state = new SopStepRunState();
        state.setSubmission(List.of());
        step.record(state, false, "Missing evidence", "editor");

        assertNull(state.getSubmission());
        assertEquals(step.maxAttempts(), state.getVerifications().size());
        assertEquals(PENDING, state.getPhase());
    }

    @Test
    void sharedDefinitionRecordsOnlyOnTheSuppliedRun() {
        Sop sop = new Sop("report", List.of(new TestStep("draft")));
        SopStepBase step = sop.steps().get(0);
        SopInput.Messages input = new SopInput.Messages(List.of(new UserMessage("First report")));
        SopRunState first = new SopRunState(input.messages(), List.of(new SopStepRunState()));
        SopRunState second = new SopRunState(List.of(), List.of(new SopStepRunState()));
        RuntimeContext context = RuntimeContext.builder().userId("alice").sessionId("one").build();

        StepVerifier.create(step.streamEvents(input, first.steps().get(0), context))
                .verifyComplete();

        assertTrue(second.steps().get(0).getVerifications().isEmpty());
        step.record(second.steps().get(0), false, "Try again", "bob");

        assertEquals(COMPLETED, first.phase());
        assertEquals(input.messages(), first.steps().get(0).getGiven());
        assertEquals(List.of(), first.steps().get(0).getSubmission());
        assertEquals(1, first.steps().get(0).getVerifications().size());
        assertEquals("alice", first.steps().get(0).getVerifications().get(0).verifier());
        assertEquals(PENDING, second.phase());
        assertEquals("bob", second.steps().get(0).getVerifications().get(0).verifier());
        assertTrue(second.steps().get(0).getGiven().isEmpty());
        assertNull(second.steps().get(0).getSubmission());
    }

    @Test
    void restoresCustomStateUsingTheStepDeclaration() {
        SopStepBase step =
                new TestStep("draft") {
                    @Override
                    public Class<ReviewState> stateType() {
                        return ReviewState.class;
                    }
                };
        ReviewState state = new ReviewState();
        state.note = "Check the chart";
        JsonCodec codec = JsonUtils.getJsonCodec();
        SopRunState run = new SopRunState(List.of(), List.of(state));
        SopRunState loaded = codec.fromJson(codec.toJson(run), SopRunState.class);

        SopStepRunState restored = codec.convertValue(loaded.steps().get(0), step.stateType());
        assertEquals(state.note, assertInstanceOf(ReviewState.class, restored).note);
    }

    @Test
    void inputsKeepTheirOwnOrderedLists() {
        List<Msg> original = List.of(new UserMessage("one"), new UserMessage("two"));
        List<Msg> messages = new ArrayList<>(original);
        ToolUseBlock call = new ToolUseBlock("id", "lookup", Map.of());
        List<ConfirmResult> decisions = new ArrayList<>(List.of(new ConfirmResult(true, call)));
        ToolResultBlock result = new ToolResultBlock("id", "lookup", List.of());
        List<ToolResultBlock> results = new ArrayList<>(List.of(result));
        var fresh = new SopInput.Messages(messages);
        var confirmations = new SopInput.Confirmations("approval", decisions);
        var external = new SopInput.ExternalResults("external", results);
        messages.clear();
        decisions.clear();
        results.clear();

        assertEquals(original, fresh.messages());
        assertEquals(call, confirmations.results().get(0).getToolCall());
        assertEquals(List.of(result), external.results());
        assertThrows(UnsupportedOperationException.class, () -> fresh.messages().clear());
        assertThrows(UnsupportedOperationException.class, () -> confirmations.results().clear());
        assertThrows(UnsupportedOperationException.class, () -> external.results().clear());
    }

    static class ReviewState extends SopStepRunState {
        public String note;
    }

    private static class TestStep extends SopStepBase {

        TestStep(String subject) {
            super(subject, "Write a draft");
        }

        TestStep(String subject, int maxAttempts) {
            super(subject, "Check the draft", maxAttempts);
        }

        @Override
        public Flux<AgentEvent> streamEvents(
                SopInput input, SopStepRunState state, RuntimeContext context) {
            return Flux.defer(
                    () -> {
                        state.setGiven(((SopInput.Messages) input).messages());
                        state.setSubmission(List.of());
                        record(state, true, "", context.getUserId());
                        return Flux.empty();
                    });
        }
    }
}
