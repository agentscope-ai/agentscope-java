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
package io.agentscope.core.sop.state;

import static io.agentscope.core.sop.state.SopPhase.AWAITING;
import static io.agentscope.core.sop.state.SopPhase.COMPLETED;
import static io.agentscope.core.sop.state.SopPhase.FAILED;
import static io.agentscope.core.sop.state.SopPhase.PENDING;
import static io.agentscope.core.sop.state.SopPhase.RUNNING;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SopRunStateTest {

    private final JsonCodec codec = JsonUtils.getJsonCodec();

    @Test
    void derivesPhaseFromLiveStepsIncludingMixedAndTerminalStates() {
        assertEquals(PENDING, new SopRunState(List.of(), List.of()).phase());
        SopStepRunState first = new SopStepRunState();
        SopStepRunState second = new SopStepRunState();
        SopRunState run = new SopRunState(List.of(), List.of(first, second));
        assertEquals(PENDING, run.phase());

        first.setPhase(RUNNING);
        assertEquals(RUNNING, run.phase());
        first.setPhase(COMPLETED);
        assertEquals(RUNNING, run.phase());
        second.setPhase(AWAITING);
        assertEquals(AWAITING, run.phase());
        second.setPhase(COMPLETED);
        assertEquals(COMPLETED, run.phase());
        first.setPhase(AWAITING);
        second.setPhase(FAILED);
        assertEquals(FAILED, run.phase());
    }

    @Test
    void serializesPhaseButIgnoresStaleAggregateOnRead() {
        SopStepRunState step = new SopStepRunState();
        step.setPhase(AWAITING);
        SopRunState run = new SopRunState(List.of(), List.of(step));
        ObjectNode json = codec.fromJson(codec.toJson(run), ObjectNode.class);
        assertEquals("AWAITING", json.path("phase").asText());
        json.put("phase", "FAILED");
        SopRunState loaded = codec.convertValue(json, SopRunState.class);
        assertEquals(AWAITING, loaded.phase());
        assertEquals(run, loaded);
    }

    @Test
    void runsKeepSeparateIdentitiesAndProtectTheirOrderedLists() {
        List<Msg> inputs = new ArrayList<>(List.of(new UserMessage("request")));
        List<SopStepRunState> steps = new ArrayList<>(List.of(new SopStepRunState()));
        SopRunState first = new SopRunState(inputs, steps);
        SopRunState second = new SopRunState(inputs, List.of(new SopStepRunState()));
        first.steps().get(0).setGiven(inputs);
        first.steps().get(0).setPhase(COMPLETED);
        steps.clear();
        inputs.clear();

        assertNotEquals(first.id(), second.id());
        assertEquals(1, first.inputs().size());
        assertEquals(first.inputs(), first.steps().get(0).getGiven());
        assertEquals(COMPLETED, first.phase());
        assertEquals(PENDING, second.phase());
        assertTrue(second.steps().get(0).getGiven().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> first.steps().clear());
        assertThrows(UnsupportedOperationException.class, () -> first.inputs().clear());
    }

    @Test
    void distinguishesNoSubmissionFromAnEmptyHandoverAfterReload() {
        SopStepRunState step = new SopStepRunState();
        step.setPhase(AWAITING);
        SopRunState run = new SopRunState(List.of(), List.of(step));
        SopRunState executorPaused = codec.fromJson(codec.toJson(run), SopRunState.class);
        assertNull(executorPaused.steps().get(0).getSubmission());

        step.setSubmission(List.of());
        SopRunState verifierPaused = codec.fromJson(codec.toJson(run), SopRunState.class);
        assertEquals(List.of(), verifierPaused.steps().get(0).getSubmission());
        assertNotEquals(executorPaused, verifierPaused);
        step.setSubmission(null);
        assertEquals(executorPaused, run);
    }

    @Test
    void fileStorePreservesInputsMediaAndOrderedVerdicts(@TempDir Path root) {
        SopStepRunState step = new SopStepRunState();
        step.setGiven(List.of(new UserMessage("review this draft")));
        List<ContentBlock> blocks = new ArrayList<>();
        blocks.add(TextBlock.builder().text("revised draft").build());
        blocks.add(
                DataBlock.builder()
                        .id("chart")
                        .name("chart.png")
                        .source(Base64Source.builder().mediaType("image/png").data("AAA=").build())
                        .build());
        step.setSubmission(blocks);
        blocks.clear();
        VerificationResult refusal = new VerificationResult(false, "missing chart", "reviewer");
        VerificationResult acceptance = new VerificationResult(true, "", "reviewer");
        step.addVerification(refusal);
        step.addVerification(acceptance);
        step.setPhase(COMPLETED);
        SopRunState run =
                new SopRunState(List.of(new UserMessage("write a report")), List.of(step));
        new JsonFileAgentStateStore(root).save("alice", "session-1", "report", run);

        SopRunState loaded =
                new JsonFileAgentStateStore(root)
                        .get("alice", "session-1", "report", SopRunState.class)
                        .orElseThrow();
        assertEquals(run, loaded);
        assertEquals(run.hashCode(), loaded.hashCode());
        SopStepRunState restored = loaded.steps().get(0);
        assertEquals(2, restored.getSubmission().size());
        assertEquals(List.of(refusal, acceptance), restored.getVerifications());
        assertThrows(
                UnsupportedOperationException.class, () -> restored.getVerifications().clear());
        assertThrows(UnsupportedOperationException.class, () -> restored.getSubmission().clear());
        restored.setPhase(FAILED);
        assertNotEquals(run, loaded);
        assertEquals(COMPLETED, run.phase());
    }

    @Test
    void keepsSubclassPropertiesFlatUntilTheConcreteStepTypeIsKnown() {
        AnnotatedStep step = new AnnotatedStep();
        step.note = "kept";
        step.revision = 1L;
        step.score = new BigDecimal("0.123456789123456789");
        SopRunState run = new SopRunState(List.of(), List.of(step));
        SopRunState loaded = codec.fromJson(codec.toJson(run), SopRunState.class);
        SopStepRunState stored = loaded.steps().get(0);
        ObjectNode json = codec.convertValue(stored, ObjectNode.class);
        assertEquals("kept", json.path("note").asText());
        assertFalse(json.has("extraFields"));
        assertEquals(run, loaded);
        assertEquals(run.hashCode(), loaded.hashCode());

        AnnotatedStep rebound = codec.convertValue(stored, AnnotatedStep.class);
        assertEquals("kept", rebound.note);
        assertEquals(1L, rebound.revision);
        assertEquals(step.score, rebound.score);
        assertEquals(stored, rebound);
        assertEquals(stored.hashCode(), rebound.hashCode());
        rebound.note = "changed";
        assertNotEquals(step, rebound);
    }

    @Test
    void documentAndJsonStoresAgreeOnStepExtensionValues() {
        AnnotatedStep step = new AnnotatedStep();
        step.revision = 1L;
        step.progress = 0.12345f;
        step.samples = Map.of("progress", List.of(0.12345f));
        step.token = new byte[] {1, 2, 3};
        step.score = new BigDecimal("100.00");
        SopRunState run = new SopRunState(List.of(), List.of(step));
        SopRunState fromDocument =
                codec.convertValue(codec.convertValue(run, Map.class), SopRunState.class);
        SopRunState fromJson = codec.fromJson(codec.toJson(run), SopRunState.class);
        assertEquals(run, fromDocument);
        assertEquals(fromDocument, fromJson);
        assertEquals(fromDocument.hashCode(), fromJson.hashCode());
        AnnotatedStep restored = codec.convertValue(fromJson.steps().get(0), AnnotatedStep.class);
        assertEquals(step.samples, restored.samples);
        assertArrayEquals(step.token, restored.token);
        assertEquals(step.score, restored.score);
    }

    @Test
    void fileListStoreDetectsSameLengthBinaryAndPreciseDecimalEdits(@TempDir Path root) {
        var store = new JsonFileAgentStateStore(root);
        AnnotatedStep step = new AnnotatedStep();
        step.token = new byte[] {1, 2, 3};
        step.score = new BigDecimal("1.000000000000000001");
        var runs = List.of(new SopRunState(List.of(), List.of(step)));
        store.save("alice", "session", "reports", runs);

        step.token = new byte[] {3, 2, 1};
        store.save("alice", "session", "reports", runs);
        var updated = store.getList("alice", "session", "reports", SopRunState.class);
        assertArrayEquals(
                step.token,
                codec.convertValue(updated.get(0).steps().get(0), AnnotatedStep.class).token);

        step.score = new BigDecimal("1.000000000000000002");
        store.save("alice", "session", "reports", runs);
        var saved = store.getList("alice", "session", "reports", SopRunState.class);
        assertEquals(
                step.score,
                codec.convertValue(saved.get(0).steps().get(0), AnnotatedStep.class).score);
        assertEquals(runs, saved);
        assertEquals(runs.hashCode(), saved.hashCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileListStoreSavesEditedRangesEvenWhenAppending(boolean append, @TempDir Path root) {
        var store = new JsonFileAgentStateStore(root);
        RangeStep step = new RangeStep();
        step.end = 1;
        SopRunState run = new SopRunState(List.of(), List.of(step));
        store.save("alice", "session", "reports", List.of(run));

        // These two ranges have the same Map.hashCode() for their extension fields.
        step.start = 1;
        step.end = 2;
        var runs = append ? List.of(run, new SopRunState(List.of(), List.of())) : List.of(run);
        store.save("alice", "session", "reports", runs);

        var saved =
                new JsonFileAgentStateStore(root)
                        .getList("alice", "session", "reports", SopRunState.class);
        RangeStep restored = codec.convertValue(saved.get(0).steps().get(0), RangeStep.class);
        assertEquals(1, restored.start);
        assertEquals(2, restored.end);
        assertEquals(runs, saved);
    }

    static class RangeStep extends SopStepRunState {
        public int start;
        public int end;
    }

    static class AnnotatedStep extends SopStepRunState {
        public String note;
        public long revision;
        public BigDecimal score;
        public float progress;
        public Map<String, List<Float>> samples;
        public byte[] token;
    }
}
