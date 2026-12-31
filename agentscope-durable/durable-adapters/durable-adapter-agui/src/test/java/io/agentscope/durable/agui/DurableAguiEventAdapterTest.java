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
package io.agentscope.durable.agui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ToolOutputDelta;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableAguiEventAdapterTest {
    private final SessionKey session = new SessionKey("tenant", "session");
    private final DurableAguiEventAdapter adapter = new DurableAguiEventAdapter();

    @Test
    void liveTextAndCommittedMessageFormOneAguiMessageLifecycle() {
        var start = adapter.map(started("message-1"));
        var delta = adapter.map(delta("message-1", "hello"));
        var completed =
                adapter.map(
                        new SessionStreamEvent.Committed(completed("message-1", "hello world")));

        assertInstanceOf(AguiEvent.TextMessageStart.class, start.get(0));
        assertEquals("hello", ((AguiEvent.TextMessageContent) delta.get(0)).delta());
        assertEquals(2, completed.size());
        assertEquals(" world", ((AguiEvent.TextMessageContent) completed.get(0)).delta());
        assertInstanceOf(AguiEvent.TextMessageEnd.class, completed.get(1));
    }

    @Test
    void committedMessageWithoutLivePreviewStillFormsACompleteLifecycle() {
        var events = adapter.committed(completed("message-2", "complete"));
        assertInstanceOf(AguiEvent.TextMessageStart.class, events.get(0));
        assertEquals("complete", ((AguiEvent.TextMessageContent) events.get(1)).delta());
        assertInstanceOf(AguiEvent.TextMessageEnd.class, events.get(2));
    }

    @Test
    void committedResultApplicationDoesNotRepeatTheToolResult() {
        var applied =
                new PublicEvent(
                        "1",
                        "applied",
                        session,
                        "main",
                        "turn",
                        "run",
                        "step",
                        "2",
                        "cursor",
                        0,
                        "tool.call.updated",
                        DurableJson.value(
                                Map.of("callId", "tool", "status", "SUCCEEDED", "applied", true)));
        assertEquals(List.of(), adapter.committed(applied));
    }

    @Test
    void childApprovalKeepsDurableIdentityWithoutAnInvocation() {
        var approval =
                new PublicEvent(
                        "1",
                        "approval",
                        session,
                        "child",
                        "child-turn",
                        null,
                        null,
                        "3",
                        "approval-cursor",
                        0,
                        "interaction.requested",
                        DurableJson.value(Map.of("id", "confirm", "kind", "confirmation")));
        var mapped = assertInstanceOf(AguiEvent.Custom.class, adapter.committed(approval).get(0));
        assertEquals("agentscope.interaction.requested", mapped.name());
        assertEquals("child", mapped.threadId());
        assertEquals("child-turn", mapped.runId());
        var payload = DurableJson.value(mapped.value());
        assertEquals("approval-cursor", payload.path("cursor").asText());
        assertEquals("confirm", payload.path("data").path("id").asText());
    }

    @Test
    void settlementAndLatePreviewsStayOutOfClosedRuns() {
        for (String status : List.of("COMPLETED", "STOPPED", "FAILED")) {
            var stream = new DurableAguiEventAdapter();
            assertInstanceOf(
                    AguiEvent.RunStarted.class,
                    stream.committed(event("run.started", "run", Map.of())).get(0));
            assertInstanceOf(
                    AguiEvent.Custom.class,
                    stream.committed(event("turn.cancel_requested", null, Map.of())).get(0));
            var end = event("run.ended", "run", Map.of("status", status));
            var terminal = stream.committed(end).get(0);
            if ("FAILED".equals(status)) assertInstanceOf(AguiEvent.RunError.class, terminal);
            else assertNull(assertInstanceOf(AguiEvent.RunFinished.class, terminal).outcome());
            for (String tail :
                    List.of(
                            "turn.succeeded",
                            "turn.cancelled",
                            "turn.failed",
                            "interaction.resolved"))
                assertEquals(List.of(), stream.committed(event(tail, null, Map.of())));
            assertEquals(
                    List.of(),
                    stream.committed(
                            event(
                                    "tool.call.updated",
                                    "run",
                                    Map.of("callId", "tool", "status", "CANCELLED"))));
            assertEquals(List.of(), stream.committed(end));
            assertEquals(List.of(), stream.map(delta("late", "late")));
            assertInstanceOf(
                    AguiEvent.RunStarted.class,
                    stream.committed(event("run.started", "next", Map.of())).get(0));
            assertEquals(
                    "next",
                    stream.committed(event("run.ended", "next", Map.of("status", "COMPLETED")))
                            .get(0)
                            .getRunId());
        }
    }

    @Test
    void aReplayOfALostRunAndItsTakeoverEmitsAWellFormedRunSequence() {
        var stream = new DurableAguiEventAdapter();
        var frames = new ArrayList<AguiEvent>();
        frames.addAll(stream.committed(event("run.started", "run-1", Map.of())));
        frames.addAll(stream.committed(event("run.lost", "run-1", Map.of("status", "LOST"))));
        frames.addAll(stream.committed(event("run.started", "run-2", Map.of())));
        frames.addAll(stream.committed(event("run.ended", "run-2", Map.of("status", "COMPLETED"))));

        assertEquals(
                List.of(
                        "RUN_STARTED:run-1",
                        "RUN_FINISHED:run-1",
                        "RUN_STARTED:run-2",
                        "RUN_FINISHED:run-2"),
                frames.stream().map(f -> f.getType() + ":" + f.getRunId()).toList());
    }

    @Test
    void settlementStaysOutOfALostRun() {
        var stream = new DurableAguiEventAdapter();
        stream.committed(event("run.started", "run", Map.of()));
        stream.committed(event("run.lost", "run", Map.of("status", "LOST")));

        for (String tail : List.of("turn.succeeded", "turn.cancelled", "turn.failed"))
            assertEquals(List.of(), stream.committed(event(tail, null, Map.of())));
        assertEquals(
                List.of(),
                stream.committed(
                        event(
                                "tool.call.updated",
                                "run",
                                Map.of("callId", "tool", "status", "SUCCEEDED"))));
    }

    @Test
    void aRunLostBeforeItStartedClosesNothing() {
        var stream = new DurableAguiEventAdapter();
        assertEquals(List.of(), stream.committed(event("run.prepared", "run", Map.of())));
        assertEquals(
                List.of(), stream.committed(event("run.lost", "run", Map.of("status", "LOST"))));
    }

    @Test
    void aRunThatEndedBeforeItStartedClosesNothing() {
        var stream = new DurableAguiEventAdapter();
        assertEquals(
                List.of(),
                stream.committed(event("run.ended", "run", Map.of("status", "COMPLETED"))));
    }

    @Test
    void suspendedRunClosesWithItsPersistedInterruptsRatherThanTurnWaiting() {
        adapter.committed(event("run.started", "run", Map.of()));
        var end =
                event(
                        "run.ended",
                        "run",
                        Map.of(
                                "status", "STOPPED",
                                "outcome", "suspended",
                                "interrupts",
                                        List.of(
                                                Map.of(
                                                        "id",
                                                        "approval-id",
                                                        "requestId",
                                                        "call-1",
                                                        "kind",
                                                        "confirmation",
                                                        "call",
                                                        Map.of(
                                                                "name",
                                                                "write",
                                                                "arguments",
                                                                Map.of("path", "test"))),
                                                Map.of(
                                                        "id",
                                                        "manual-id",
                                                        "requestId",
                                                        "call-2",
                                                        "kind",
                                                        "external_execution"))));
        var terminal = assertInstanceOf(AguiEvent.RunFinished.class, adapter.committed(end).get(0));
        var outcome =
                assertInstanceOf(AguiEvent.RunFinishedInterruptOutcome.class, terminal.outcome());
        assertEquals("run", terminal.runId());
        assertEquals(
                List.of("approval-id", "manual-id"),
                outcome.interrupts().stream().map(AguiEvent.Interrupt::id).toList());
        assertEquals("call-1", outcome.interrupts().get(0).toolCallId());
        assertEquals(Map.of("type", "boolean"), outcome.interrupts().get(0).responseSchema());
        assertNull(outcome.interrupts().get(1).responseSchema());
        assertEquals(List.of(), adapter.committed(event("turn.waiting", null, Map.of())));
        assertInstanceOf(
                AguiEvent.RunStarted.class,
                adapter.committed(event("run.started", "resumed", Map.of())).get(0));
    }

    private PublicEvent event(String type, String runId, Map<String, ?> data) {
        return new PublicEvent(
                "1",
                type,
                session,
                "main",
                "turn",
                runId,
                null,
                "1",
                "cursor",
                0,
                type,
                DurableJson.value(data));
    }

    @Test
    void toolOutputPreviewDoesNotBecomeAnAguiToolResult() {
        var data = new ToolOutputDelta("call", "execution", 1, 0, 0, 3, "YWJj");
        var delta =
                new SessionStreamEvent.EventDelta(
                        "call",
                        EventDeltaType.TOOL_OUTPUT,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(data));
        var preview = assertInstanceOf(AguiEvent.Custom.class, adapter.map(delta).get(0));
        assertEquals("agentscope.tool_output_delta", preview.name());
        assertEquals(DurableJson.value(data), DurableJson.value(preview.value()));
    }

    private SessionStreamEvent.PreviewStarted started(String id) {
        return new SessionStreamEvent.PreviewStarted(
                id,
                EventDeltaType.MESSAGE,
                "main",
                "turn",
                "run",
                "step",
                DurableJson.value(Map.of("messageId", id)));
    }

    private SessionStreamEvent.EventDelta delta(String id, String text) {
        return new SessionStreamEvent.EventDelta(
                id,
                EventDeltaType.MESSAGE,
                "text-1",
                "main",
                "turn",
                "run",
                "step",
                DurableJson.value(Map.of("messageId", id, "text", text)));
    }

    private PublicEvent completed(String id, String text) {
        return new PublicEvent(
                "1",
                "event",
                session,
                "main",
                "turn",
                "run",
                "step",
                "1",
                "cursor",
                1,
                "message.completed",
                DurableJson.value(
                        Map.of(
                                "messageId",
                                id,
                                "attempt",
                                1,
                                "revision",
                                0,
                                "text",
                                text,
                                "message",
                                Map.of(
                                        "schemaVersion",
                                        "1",
                                        "messageId",
                                        id,
                                        "role",
                                        "assistant",
                                        "content",
                                        List.of(Map.of("type", "text", "text", text))))));
    }
}
