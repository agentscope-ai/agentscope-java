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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ToolOutputDelta;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;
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
    void committedThinkingReplaysAsReasoningMessage() {
        var events = adapter.committed(completedWithThinking("message-3", "让我思考一下", "答案"));
        assertEquals(6, events.size());
        assertInstanceOf(AguiEvent.ReasoningMessageStart.class, events.get(0));
        assertEquals("让我思考一下", ((AguiEvent.ReasoningMessageContent) events.get(1)).delta());
        assertInstanceOf(AguiEvent.ReasoningMessageEnd.class, events.get(2));
        assertInstanceOf(AguiEvent.TextMessageStart.class, events.get(3));
        assertEquals("答案", ((AguiEvent.TextMessageContent) events.get(4)).delta());
        assertInstanceOf(AguiEvent.TextMessageEnd.class, events.get(5));
    }

    @Test
    void committedThinkingArrayReplaysAsReasoningMessage() {
        var events = adapter.committed(completedWithThinkingArray("message-4", "让我思考一下", "答案"));
        assertEquals(6, events.size());
        assertInstanceOf(AguiEvent.ReasoningMessageStart.class, events.get(0));
        assertEquals("让我思考一下", ((AguiEvent.ReasoningMessageContent) events.get(1)).delta());
        assertInstanceOf(AguiEvent.ReasoningMessageEnd.class, events.get(2));
        assertInstanceOf(AguiEvent.TextMessageStart.class, events.get(3));
        assertEquals("答案", ((AguiEvent.TextMessageContent) events.get(4)).delta());
        assertInstanceOf(AguiEvent.TextMessageEnd.class, events.get(5));
    }

    @Test
    void liveThinkingDeltaOpensReasoningBubble() {
        var delta =
                new SessionStreamEvent.EventDelta(
                        "thinking-1",
                        EventDeltaType.THINKING,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(Map.of("text", "思考中", "blockId", "block-1")));
        var events = adapter.map(delta);
        assertInstanceOf(AguiEvent.ReasoningMessageStart.class, events.get(0));
        assertEquals("思考中", ((AguiEvent.ReasoningMessageContent) events.get(1)).delta());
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
    void committedToolArgumentsDoNotDuplicateLiveDeltas() {
        var delta =
                new SessionStreamEvent.EventDelta(
                        "arg-1",
                        EventDeltaType.TOOL_ARGUMENTS,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(
                                Map.of(
                                        "toolCallId",
                                        "call-1",
                                        "name",
                                        "read_file",
                                        "text",
                                        "{\"path\":\"/a\"}")));
        var live = adapter.map(delta);
        assertInstanceOf(AguiEvent.ToolCallStart.class, live.get(0));
        assertEquals("{\"path\":\"/a\"}", ((AguiEvent.ToolCallArgs) live.get(1)).delta());

        var requested =
                new PublicEvent(
                        "1",
                        "event",
                        session,
                        "main",
                        "turn",
                        "run",
                        "step",
                        "2",
                        "cursor",
                        2,
                        "tool.call.updated",
                        DurableJson.value(
                                Map.of(
                                        "callId", "call-1",
                                        "status", "REQUESTED",
                                        "name", "read_file",
                                        "arguments", Map.of("path", "/a"))));
        var committed = adapter.committed(requested);
        // Live already delivered the complete value; committed must not append a second copy.
        assertEquals(1, committed.size());
        assertInstanceOf(AguiEvent.ToolCallEnd.class, committed.get(0));
    }

    @Test
    void committedToolArgumentsFillMissingSuffix() {
        var delta =
                new SessionStreamEvent.EventDelta(
                        "arg-1",
                        EventDeltaType.TOOL_ARGUMENTS,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(
                                Map.of(
                                        "toolCallId",
                                        "call-1",
                                        "name",
                                        "read_file",
                                        "text",
                                        "{\"path\":\"/a\"")));
        adapter.map(delta);

        var requested =
                new PublicEvent(
                        "1",
                        "event",
                        session,
                        "main",
                        "turn",
                        "run",
                        "step",
                        "2",
                        "cursor",
                        2,
                        "tool.call.updated",
                        DurableJson.value(
                                Map.of(
                                        "callId",
                                        "call-1",
                                        "status",
                                        "REQUESTED",
                                        "name",
                                        "read_file",
                                        "arguments",
                                        DurableJson.parse("{\"path\":\"/a\",\"mode\":\"r\"}"))));
        var committed = adapter.committed(requested);
        assertEquals(2, committed.size());
        assertInstanceOf(AguiEvent.ToolCallArgs.class, committed.get(0));
        assertEquals(",\"mode\":\"r\"}", ((AguiEvent.ToolCallArgs) committed.get(0)).delta());
        assertInstanceOf(AguiEvent.ToolCallEnd.class, committed.get(1));
    }

    @Test
    void placeholderNamedFragmentIsFlushedWithTheFirstRealToolFragment() {
        var placeholder =
                new SessionStreamEvent.EventDelta(
                        "arg-1",
                        EventDeltaType.TOOL_ARGUMENTS,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(
                                Map.of(
                                        "toolCallId",
                                        "call-1",
                                        "name",
                                        "__fragment__",
                                        "text",
                                        "{\"path\"")));
        assertEquals(List.of(), adapter.map(placeholder));

        var real =
                new SessionStreamEvent.EventDelta(
                        "arg-2",
                        EventDeltaType.TOOL_ARGUMENTS,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(
                                Map.of(
                                        "toolCallId",
                                        "call-1",
                                        "name",
                                        "read_file",
                                        "text",
                                        ":\"/a\"}")));
        var live = adapter.map(real);
        assertInstanceOf(AguiEvent.ToolCallStart.class, live.get(0));
        assertEquals("{\"path\":\"/a\"}", ((AguiEvent.ToolCallArgs) live.get(1)).delta());

        var requested =
                new PublicEvent(
                        "1",
                        "event",
                        session,
                        "main",
                        "turn",
                        "run",
                        "step",
                        "2",
                        "cursor",
                        2,
                        "tool.call.updated",
                        DurableJson.value(
                                Map.of(
                                        "callId",
                                        "call-1",
                                        "status",
                                        "REQUESTED",
                                        "name",
                                        "read_file",
                                        "arguments",
                                        DurableJson.parse("{\"path\":\"/a\"}"))));
        var committed = adapter.committed(requested);
        // The live stream already delivered the full value, so only the END remains.
        assertEquals(1, committed.size());
        assertInstanceOf(AguiEvent.ToolCallEnd.class, committed.get(0));
    }

    @Test
    void toolArgumentsCloseAnOpenReasoningBubbleFirst() {
        var thinking =
                new SessionStreamEvent.EventDelta(
                        "thinking-1",
                        EventDeltaType.THINKING,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(Map.of("text", "思考中", "blockId", "block-1")));
        adapter.map(thinking);

        var call =
                new SessionStreamEvent.EventDelta(
                        "arg-1",
                        EventDeltaType.TOOL_ARGUMENTS,
                        null,
                        "main",
                        "turn",
                        "run",
                        "step",
                        DurableJson.value(
                                Map.of(
                                        "toolCallId",
                                        "call-1",
                                        "name",
                                        "read_file",
                                        "text",
                                        "{\"path\":\"/a\"}")));
        var events = adapter.map(call);
        // AG-UI requires the reasoning bubble to close before the next visible output.
        assertInstanceOf(AguiEvent.ReasoningMessageEnd.class, events.get(0));
        assertInstanceOf(AguiEvent.ToolCallStart.class, events.get(1));
        assertInstanceOf(AguiEvent.ToolCallArgs.class, events.get(2));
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

    private PublicEvent completedWithThinking(String id, String thinking, String text) {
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
                                        List.of(
                                                Map.of("type", "thinking", "thinking", thinking),
                                                Map.of("type", "text", "text", text))))));
    }

    private PublicEvent completedWithThinkingArray(String id, String thinking, String text) {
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
                                        List.of(Map.of("type", "text", "text", text)),
                                        "thinking",
                                        List.of(thinking)))));
    }

    @Test
    void extensionAfterTerminalFrameIsNotReplayedAsCustom() {
        // run.ended emits the terminal frame and marks the run finished.
        var ended =
                new PublicEvent(
                        "1",
                        "event",
                        session,
                        "main",
                        "turn",
                        "run",
                        null,
                        "1",
                        "cursor",
                        1,
                        "run.ended",
                        DurableJson.value(Map.of("status", "STOPPED")));
        assertInstanceOf(AguiEvent.RunFinished.class, adapter.committed(ended).get(0));

        // Result metadata is flushed after the recorder's final commit; its x.* event replays
        // after run.ended. A CUSTOM there makes AG-UI clients reject the stream.
        var metadata =
                new PublicEvent(
                        "2",
                        "event",
                        session,
                        "main",
                        "turn",
                        "run",
                        null,
                        "2",
                        "cursor",
                        2,
                        "x.result_metadata",
                        DurableJson.value(Map.of("references", List.of("r1"))));
        assertEquals(List.of(), adapter.committed(metadata));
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

    @Test
    void redeliveredStepEventsDoNotRepeatAguiSteps() {
        var started = stepEvent("step-1", "1", "step.started");
        var first = adapter.committed(started);
        assertEquals(1, first.size());
        assertInstanceOf(AguiEvent.StepStarted.class, first.get(0));
        // At-least-once redelivery of the same START must be ignored.
        assertEquals(List.of(), adapter.committed(started));

        var ended = stepEvent("step-1", "2", "step.ended");
        var finished = adapter.committed(ended);
        assertEquals(1, finished.size());
        assertInstanceOf(AguiEvent.StepFinished.class, finished.get(0));
        // At-least-once redelivery of the same END must be ignored.
        assertEquals(List.of(), adapter.committed(ended));
    }

    @Test
    void reconnectedMidStepSynthesizesOneStartBeforeFinish() {
        var ended = stepEvent("step-1", "1", "step.ended");
        var events = adapter.committed(ended);
        // A connection that never saw the start still emits START before FINISHED.
        assertEquals(2, events.size());
        assertInstanceOf(AguiEvent.StepStarted.class, events.get(0));
        assertInstanceOf(AguiEvent.StepFinished.class, events.get(1));
        // A redelivery of the same END is ignored even after the synthesized start.
        assertEquals(List.of(), adapter.committed(ended));
    }

    @Test
    void parkedRunClosesStepsSoALateStartIsIgnored() {
        var started = stepEvent("step-1", "1", "step.started");
        adapter.committed(started);

        var waiting =
                new PublicEvent(
                        "1",
                        "w",
                        session,
                        "main",
                        "turn",
                        "run",
                        null,
                        "2",
                        "cursor",
                        0,
                        "turn.waiting",
                        DurableJson.value(Map.of("interactions", List.of(Map.of("id", "i")))));
        var events = adapter.committed(waiting);
        assertTrue(events.stream().anyMatch(AguiEvent.StepFinished.class::isInstance));
        // A late/redelivered START for the parked step must not reopen it.
        assertEquals(List.of(), adapter.committed(started));
    }

    private static PublicEvent stepEvent(String stepId, String eventId, String type) {
        return new PublicEvent(
                "1",
                eventId,
                new SessionKey("tenant", "session"),
                "main",
                "turn",
                "run",
                stepId,
                "2",
                "cursor",
                0,
                type,
                DurableJson.value(Map.of()));
    }
}
