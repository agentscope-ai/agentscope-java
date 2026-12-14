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
package io.agentscope.core.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.AgentState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class InvocationRecorderAtomicFactTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalRequestAndReplyCheckpointAreCommittedTogether(boolean failedCheckpoint) {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var calls =
                List.of(
                        ToolUseBlock.builder().id("quote-a").name("external").build(),
                        ToolUseBlock.builder().id("quote-b").name("external").build());
        var assistant = new AssistantMessage("quotes").withContent(List.copyOf(calls));
        state.contextMutable().add(assistant);
        var recorder = new InvocationRecorder(log, null, "original", null);
        try {
            recorder.start(List.of(), state).block();
            long originalHead = log.head().seq();
            var request = new RequireExternalExecutionEvent("reply-1", calls);
            if (failedCheckpoint) {
                var broken = mock(AgentState.class);
                when(broken.toJson()).thenThrow(new IllegalStateException("checkpoint failed"));
                assertThrows(
                        IllegalStateException.class,
                        () -> recorder.captureExternalRequest(broken, request));
                assertThrows(JournalException.class, () -> recorder.flush().block());
                assertEquals(originalHead, log.head().seq());
                assertEquals(Set.of(), ThreadInteractions.pending(log).keySet());
            } else {
                state.contextMutable()
                        .set(
                                0,
                                assistant.withMetadata(
                                        Map.of(
                                                Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID,
                                                "reply-1")));
                recorder.captureExternalRequest(state, request);
                recorder.flush().block();
                assertEquals(
                        Set.of("quote-a", "quote-b"), ThreadInteractions.pending(log).keySet());
                var restored = JournalProjection.read(log).restore();
                assertEquals(
                        "reply-1",
                        restored.getContext()
                                .get(0)
                                .getMetadata()
                                .get(Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID));
            }
        } finally {
            recorder.close();
        }
        if (!failedCheckpoint) {
            var reopened = new InvocationRecorder(log, null, "resumed", null);
            try {
                assertEquals("quote-a", reopened.initialExternalRequest("quote-a").getId());
                assertEquals("quote-b", reopened.initialExternalRequest("quote-b").getId());
                assertEquals("reply-1", reopened.initialExternalReplyId("quote-a"));
                assertEquals("reply-1", reopened.initialExternalReplyId("quote-b"));
                assertEquals("", reopened.initialExternalReplyId("missing"));
            } finally {
                reopened.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalAnswerAndItsContextAreCommittedTogether(boolean failedCheckpoint) {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var calls =
                List.of(
                        ToolUseBlock.builder().id("quote-a").name("external").build(),
                        ToolUseBlock.builder().id("quote-b").name("external").build());
        state.contextMutable().add(new AssistantMessage("quotes").withContent(List.copyOf(calls)));
        var recorder = new InvocationRecorder(log, null, "original", null);
        try {
            recorder.start(List.of(), state).block();
            recorder.observe(new RequireExternalExecutionEvent("reply", calls));
            recorder.checkpointNow(state, "waiting");
            long originalHead = log.head().seq();
            var result = ToolResultBlock.success("A").withIdAndName("quote-a", "external");
            var answer = new ExternalExecutionResultEvent("reply", List.of(result));
            if (failedCheckpoint) {
                var broken = mock(AgentState.class);
                when(broken.toJson()).thenThrow(new IllegalStateException("checkpoint failed"));
                assertThrows(
                        IllegalStateException.class,
                        () -> recorder.captureExternalResults(broken, answer));
                assertThrows(JournalException.class, () -> recorder.flush().block());
                assertEquals(originalHead, log.head().seq());
                assertEquals(
                        Set.of("quote-a", "quote-b"), ThreadInteractions.pending(log).keySet());
            } else {
                state.contextMutable().add(new ToolResultMessage(result));
                recorder.captureExternalResults(state, answer);
                recorder.flush().block();
                assertEquals(Set.of("quote-b"), ThreadInteractions.pending(log).keySet());
                assertEquals(
                        List.of("quote-a"),
                        JournalProjection.read(log).restore().getContext().stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .map(ToolResultBlock::getId)
                                .toList());
            }
        } finally {
            recorder.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"completed", "cancelled", "MAX_ITERATIONS", "ALL_TOOLS_DENIED"})
    void terminalNativeCallsNeverLendTheirBudgetToTheNextCall(String terminal) {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var first = new InvocationRecorder(log, null, "first", null);
        first.start(List.of(), state).block();
        first.step(9);
        first.reasoningCompleted(9);
        if (terminal.equals("MAX_ITERATIONS") || terminal.equals("ALL_TOOLS_DENIED")) {
            first.result(
                    new AssistantMessage("stopped")
                            .withGenerateReason(GenerateReason.valueOf(terminal)));
            first.finish(state, "completed").block();
        } else first.finish(state, terminal).block();
        var next = new InvocationRecorder(log, null, "next", null);
        try {
            assertEquals(new AgentExecutionPosition(0, 0), next.executionPosition());
        } finally {
            next.close();
        }
    }

    @Test
    void nativeReconciliationPreservesSourceAndPositionWithoutInventingAnInvocation() {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var previous =
                ToolResultMessage.builder()
                        .result(
                                ToolResultBlock.text("previous")
                                        .withIdAndName("tool", "external")
                                        .withState(ToolResultState.SUCCESS))
                        .build();
        var decision =
                new AssistantMessage("current decision")
                        .withContent(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("tool")
                                                .name("external")
                                                .build()));
        var incomplete =
                ToolResultMessage.builder()
                        .result(
                                ToolResultBlock.text("incomplete")
                                        .withIdAndName("tool", "external")
                                        .withState(ToolResultState.INTERRUPTED))
                        .build();
        state.contextMutable().addAll(List.of(previous, decision, incomplete));
        var first = new InvocationRecorder(log, null, "first", null);
        first.start(List.of(), state).block();
        first.step(1);
        first.reasoningCompleted(1);
        first.checkpointNow(state, "decision");
        first.recordNow("tool/dispatch", Map.of("toolCallId", "tool"));
        first.close();
        assertThrows(
                JournalException.class, () -> new InvocationRecorder(log, null, "blocked", null));
        ThreadRecovery.reconcile(
                log,
                Map.of("tool", ToolResultBlock.text("verified").withIdAndName("tool", "external")),
                "operator verified");
        var projection = JournalProjection.read(log);
        assertEquals("first", projection.positionRunId());
        var repaired = projection.restore().getContext();
        assertEquals(3, repaired.size());
        assertEquals(previous.getId(), repaired.get(0).getId());
        assertEquals(decision.getId(), repaired.get(1).getId());
        assertNotEquals(incomplete.getId(), repaired.get(2).getId());
        var resumed = new InvocationRecorder(log, null, "resumed", null);
        try {
            assertEquals(new AgentExecutionPosition(2, 1), resumed.executionPosition());
            assertEquals(
                    1,
                    log.readAfter(0, 100).stream()
                            .map(JournalEvent::executionRunId)
                            .distinct()
                            .count());
        } finally {
            resumed.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"suspended", "interrupted", "failed", "crash"})
    void nativeContinuationUsesCommittedInvocationAndFreshCallsResetProgress(String stop) {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var first = new InvocationRecorder(log, null, "first", null);
        first.start(List.of(), state).block();
        first.step(1);
        String sourceStep = first.stepId();
        first.reasoningCompleted(1);
        first.checkpointNow(state, "decision_applied");
        if ("crash".equals(stop)) first.close();
        else first.finish(state, stop).block();

        var resumed = new InvocationRecorder(log, null, "second", null);
        assertNull(resumed.turnId());
        assertEquals(new AgentExecutionPosition(2, 1), resumed.executionPosition());
        resumed.start(List.of(), state).block();
        resumed.resumeStep(1);
        String nextStep = resumed.stepId();
        assertNotEquals(sourceStep, nextStep);
        resumed.finish(state, "completed").block();
        var fact =
                log.readAfter(0, 100).stream()
                        .filter(
                                e ->
                                        "step/start".equals(e.type())
                                                && nextStep.equals(e.data().get("stepId")))
                        .findFirst()
                        .orElseThrow();
        assertEquals(sourceStep, fact.data().get("resumedFromStepId"));

        var next = new InvocationRecorder(log, null, "third", null);
        assertEquals(new AgentExecutionPosition(0, 0), next.executionPosition());
        next.start(List.of(), state).block();
        next.close(); // Crash before the first model boundary of a fresh invocation.
        var recovered = new InvocationRecorder(log, null, "fourth", null);
        assertEquals(new AgentExecutionPosition(0, 0), recovered.executionPosition());
        recovered.start(List.of(), state).block();
        recovered.step(0);
        String freshStep = recovered.stepId();
        recovered.finish(state, "completed").block();
        var fresh =
                log.readAfter(0, 100).stream()
                        .filter(
                                e ->
                                        "step/start".equals(e.type())
                                                && freshStep.equals(e.data().get("stepId")))
                        .findFirst()
                        .orElseThrow();
        assertNull(fresh.data().get("resumedFromStepId"));
    }

    @Test
    void progressIsCheckpointedEvenWithoutStateChangesAndBelongsToOneTurn() {
        var log = new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").build();
        var first = new InvocationRecorder(log, "turn", "first", null);
        first.start(List.of(), state).block();
        first.step(0);
        first.reasoningCompleted(0);
        first.checkpointNow(state, "decision_applied");
        assertEquals(
                new AgentExecutionPosition(1, 0), JournalProjection.read(log).executionPosition());
        first.step(1);
        first.reasoningCompleted(1);
        first.checkpointNow(state, "progress_only");
        assertEquals(
                new AgentExecutionPosition(2, 1), JournalProjection.read(log).executionPosition());
        first.finish(state, "suspended").block();
        var resumed = new InvocationRecorder(log, "turn", "second", null);
        assertEquals(new AgentExecutionPosition(2, 1), resumed.executionPosition());
        resumed.start(List.of(), state).block();
        resumed.resumeStep(1);
        resumed.checkpointNow(state, "tool_applied");
        assertEquals(
                new AgentExecutionPosition(2, 1), JournalProjection.read(log).executionPosition());
        resumed.finish(state, "completed").block();
        var next = new InvocationRecorder(log, "next-turn", "third", null);
        try {
            assertEquals(new AgentExecutionPosition(0, 0), next.executionPosition());
        } finally {
            next.close();
        }
    }

    @Test
    void changedAndUnchangedStateEachCommitTheirInputReceiptWithOneCheckpoint() {
        var log =
                spy(
                        new InMemoryThreadJournalStore()
                                .open(new ThreadKey("u", "a", "s", "main"), null));
        var batches = new ArrayList<List<JournalEvent>>();
        doAnswer(
                        call -> {
                            batches.add(List.copyOf(call.getArgument(3)));
                            return call.callRealMethod();
                        })
                .when(log)
                .commit(any(), anyString(), anyLong(), anyList());
        var state = AgentState.builder().sessionId("s").build();
        var recorder = new InvocationRecorder(log, "turn", "run", null);
        try {
            recorder.checkpointNow(state, "initial");
            batches.clear();
            recorder.checkpointedRecordNow(
                    state, "unchanged", "input/applied", Map.of("commandIds", List.of("first")));
            assertAtomic(batches, state);
            batches.clear();
            state.contextMutable().add(new UserMessage("added"));
            recorder.checkpointedRecordNow(
                    state, "changed", "input/applied", Map.of("commandIds", List.of("second")));
            assertAtomic(batches, state);
        } finally {
            recorder.close();
        }
        assertEquals(1, JournalProjection.read(log).restore().getContext().size());
        assertEquals(
                List.of("first", "second"),
                log.readAfter(0, 100).stream()
                        .filter(event -> "input/applied".equals(event.type()))
                        .flatMap(event -> ((List<?>) event.data().get("commandIds")).stream())
                        .toList());
    }

    private void assertAtomic(List<List<JournalEvent>> batches, AgentState state) {
        assertEquals(1, batches.size());
        assertEquals(
                1,
                batches.get(0).stream()
                        .filter(event -> "input/applied".equals(event.type()))
                        .count());
        var checkpoints =
                batches.get(0).stream()
                        .filter(event -> "state/checkpoint".equals(event.type()))
                        .toList();
        assertEquals(1, checkpoints.size());
        assertEquals(state.toJson(), checkpoints.get(0).data().get("stateJson"));
    }
}
