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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agui.AguiInterruptConstants;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.ToolOutputDelta;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Stateful Durable-to-AG-UI 1.0 mapping. One adapter belongs to one stream and reconciles live
 * message previews with their authoritative committed message.
 */
public final class DurableAguiEventAdapter {
    private final Set<String> messages = new HashSet<>();
    private final Map<String, StringBuilder> messageText = new HashMap<>();
    private final Set<String> tools = new HashSet<>();

    /** Steps started on this connection, so a replayed END can open its missing START first. */
    private final Set<String> steps = new HashSet<>();

    /** Native event ids already delivered as text/argument deltas (live or committed). */
    private final Set<String> deliveredDeltas = new HashSet<>();

    /** Committed REQUESTED events already turned into a tool card; guards duplicate END frames. */
    private final Set<String> requestedToolCalls = new HashSet<>();

    /** Terminal tool results already delivered; value records whether it carried real content. */
    private final Map<String, Boolean> toolResults = new HashMap<>();

    /**
     * Argument fragments already appended on this connection, per call. The committed REQUESTED
     * event carries the authoritative arguments; AG-UI's TOOL_CALL_ARGS is append-only, so the
     * committed side must send only the suffix not yet delivered, or nothing when the live stream
     * already produced the complete value. Otherwise the client concatenates two full JSON copies
     * and the card renders as an empty object.
     */
    private final Map<String, StringBuilder> deliveredToolArguments = new HashMap<>();

    private final Set<String> finishedRuns = new HashSet<>();

    /** Steps already closed on this connection; at-least-once redelivery must not repeat them. */
    private final Set<String> finishedSteps = new HashSet<>();

    /** Live reasoning bubbles opened on this connection, keyed by id. */
    private final Set<String> reasoningMessages = new HashSet<>();

    /** Live reasoning text per id, used to top up the committed copy on reconnect. */
    private final Map<String, StringBuilder> reasoningText = new HashMap<>();

    /** Reasoning ids already previewed live on this connection. */
    private final Set<String> deliveredReasoning = new HashSet<>();

    /** Reasoning ids already materialized from a committed message. */
    private final Set<String> committedReasoning = new HashSet<>();

    private String openReasoning;

    /** Reasons that park the Run for human input; their run.ended is not terminal. */
    private static final Set<String> PARKED_RUN_REASONS =
            Set.of("suspended", "PERMISSION_ASKING", "TOOL_SUSPENDED");

    private static final Map<String, Object> CONFIRM_RESPONSE_SCHEMA = Map.of("type", "boolean");

    public List<AguiEvent> map(SessionStreamEvent event) {
        Objects.requireNonNull(event);
        if (event instanceof SessionStreamEvent.Committed committed)
            return committed(committed.event());
        if (event instanceof SessionStreamEvent.PreviewStarted preview) {
            if (preview.previewType() != EventDeltaType.MESSAGE) return List.of();
            return startMessage(
                    preview.threadId(), require(preview.runId(), "runId"), preview.data());
        }
        if (event instanceof SessionStreamEvent.EventDelta delta) {
            if (delta.deltaType() == EventDeltaType.TOOL_PROGRESS)
                return toolPreview(
                        delta.threadId(),
                        delta.runId(),
                        "agentscope.tool_progress_delta",
                        delta.data());
            if (delta.deltaType() == EventDeltaType.TOOL_OUTPUT)
                return toolPreview(
                        delta.threadId(),
                        delta.runId(),
                        "agentscope.tool_output_delta",
                        delta.data());
            if (delta.sourceEventId() != null && deliveredDeltas.contains(delta.sourceEventId()))
                return List.of();
            if (delta.deltaType() != EventDeltaType.MESSAGE
                    && delta.deltaType() != EventDeltaType.TOOL_ARGUMENTS
                    && delta.deltaType() != EventDeltaType.THINKING) return List.of();
            String runId = require(delta.runId(), "runId");
            List<AguiEvent> result =
                    switch (delta.deltaType()) {
                        case MESSAGE -> messageDelta(delta.threadId(), runId, delta.data());
                        case TOOL_ARGUMENTS -> toolArguments(delta.threadId(), runId, delta.data());
                        case THINKING ->
                                thinkingDelta(
                                        delta.threadId(),
                                        runId,
                                        delta.turnId(),
                                        delta.stepId(),
                                        delta.data());
                        default -> List.of();
                    };
            // Claim the source event only when it actually produced a frame: a dropped preview
            // must not suppress its committed twin.
            if (!result.isEmpty() && delta.sourceEventId() != null)
                deliveredDeltas.add(delta.sourceEventId());
            return result;
        }
        return List.of();
    }

    List<AguiEvent> committed(PublicEvent event) {
        Objects.requireNonNull(event);
        String threadId = event.threadId();
        String runId = event.runId();
        return switch (event.type()) {
            case "run.started" ->
                    List.of(new AguiEvent.RunStarted(threadId, require(runId, "runId")));
            case "run.ended" -> runEnded(event);
            case "step.started" -> stepStarted(event);
            case "step.ended" -> stepEnded(event);
            case "message.completed" -> message(event);
            case "model.call.ended" -> stoppedPartial(event);
            case "turn.waiting" -> waiting(event);
            case "tool.call.updated" -> tool(event);
            case "turn.delegated",
                    "tool.delegated",
                    "turn.resumed",
                    "turn.cancel_requested",
                    "turn.cancelled",
                    "turn.succeeded",
                    "turn.failed",
                    "interaction.requested",
                    "interaction.resolved",
                    "x.remote-subagent.admitted",
                    "x.remote-subagent.progress",
                    "x.remote-subagent.control",
                    "x.remote-subagent.outcome" ->
                    List.of(
                            new AguiEvent.Custom(
                                    threadId,
                                    runId == null ? require(event.turnId(), "turnId") : runId,
                                    "agentscope." + event.type(),
                                    DurableJson.convert(DurableJson.value(event), Object.class),
                                    event.occurredAt(),
                                    null));
            default -> extension(event);
        };
    }

    List<AguiEvent> live(LiveEvent event) {
        Objects.requireNonNull(event);
        String threadId = event.threadId();
        if (ToolOutputDelta.TYPE.equals(event.type()))
            return toolPreview(
                    threadId, event.runId(), "agentscope.tool_output_delta", event.data());
        if ("tool.progress.delta".equals(event.type()))
            return toolPreview(
                    threadId, event.runId(), "agentscope.tool_progress_delta", event.data());
        String runId = require(event.runId(), "runId");
        var data = event.data();
        return switch (event.type()) {
            case "message.started" -> startMessage(threadId, runId, data);
            case "message.delta" -> messageDelta(threadId, runId, data);
            case "tool.arguments.delta" -> toolArguments(threadId, runId, data);
            // Result metadata is published live by the adapter; the committed copy replays on
            // reconnect. Both reach the client as the same CUSTOM frame name.
            case "x.result_metadata" ->
                    List.of(
                            new AguiEvent.Custom(
                                    threadId,
                                    runId,
                                    event.type(),
                                    DurableJson.convert(data, Object.class)));
            default -> List.of();
        };
    }

    private static List<AguiEvent> toolPreview(
            String threadId, String runId, String name, JsonNode data) {
        if (runId == null) return List.of();
        return List.of(
                new AguiEvent.Custom(
                        threadId, runId, name, DurableJson.convert(data, Object.class)));
    }

    /**
     * Application-owned extension events (x.*) carry no framework state to reconcile. Forward them
     * unchanged as CUSTOM frames so a client reads the same value live and from a replay; the
     * framework stays unaware of their payload.
     */
    private List<AguiEvent> extension(PublicEvent event) {
        if (!event.type().startsWith("x.") || event.runId() == null) return List.of();
        // A run's terminal frame (run.ended / turn.waiting) is emitted before this check in the
        // committed replay. Result metadata is flushed after the recorder's final commit, so its
        // x.* event replays after run.ended; emitting a CUSTOM there makes AG-UI clients fail with
        // "run has already finished". Suppress x.* once the run is finished.
        if (finishedRuns.contains(event.runId())) return List.of();
        return List.of(
                new AguiEvent.Custom(
                        event.threadId(),
                        event.runId(),
                        event.type(),
                        DurableJson.convert(event.data(), Object.class)));
    }

    /** A Turn entered WAITING: end the Run with its pending interactions as AG-UI interrupts. */
    private List<AguiEvent> waiting(PublicEvent event) {
        var interactions = event.data().path("interactions");
        String runId = event.runId();
        if (runId == null || !interactions.isArray() || interactions.isEmpty()) return List.of();
        if (!finishedRuns.add(runId)) return List.of();
        var result = new ArrayList<AguiEvent>();
        closeReasoning(event.threadId(), runId, result);
        for (String messageId : List.copyOf(messages))
            result.add(new AguiEvent.TextMessageEnd(event.threadId(), runId, messageId));
        for (String callId : List.copyOf(tools))
            result.add(new AguiEvent.ToolCallEnd(event.threadId(), runId, callId));
        // A parked Turn may never emit step.ended; close steps last, after messages and tools.
        for (String key : List.copyOf(steps)) {
            String stepId = key.substring(key.indexOf('\u0000') + 1);
            result.add(new AguiEvent.StepFinished(event.threadId(), runId, stepId));
            // Record the step closed so a late or redelivered step.started on this connection
            // cannot reopen a step the parked Run already finished.
            finishedSteps.add(key);
        }
        steps.clear();
        var interrupts = new ArrayList<AguiEvent.Interrupt>();
        for (var interaction : interactions) interrupts.add(interrupt(interaction));
        result.add(
                new AguiEvent.RunFinished(
                        event.threadId(),
                        runId,
                        null,
                        new AguiEvent.RunFinishedInterruptOutcome(List.copyOf(interrupts))));
        messages.clear();
        messageText.clear();
        tools.clear();
        return List.copyOf(result);
    }

    private static AguiEvent.Interrupt interrupt(JsonNode interaction) {
        String interruptId = interaction.required("id").asText();
        String requestId = interaction.path("requestId").asText(null);
        String kind = interaction.path("kind").asText();
        var call = interaction.path("call");
        String toolName = call.path("name").asText("tool");
        boolean confirmation = "confirmation".equals(kind);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(
                AguiInterruptConstants.METADATA_AGENTSCOPE_INTERRUPT_KIND,
                confirmation ? AguiInterruptConstants.INTERRUPT_KIND_PERMISSION_CONFIRM : kind);
        metadata.put(AguiInterruptConstants.METADATA_TOOL_NAME, toolName);
        metadata.put("automatic", interaction.path("automatic").asBoolean());
        if (requestId != null) metadata.put("requestId", requestId);
        if (call.hasNonNull("arguments"))
            metadata.put(
                    AguiInterruptConstants.METADATA_TOOL_INPUT,
                    DurableJson.convert(call.get("arguments"), Object.class));
        return new AguiEvent.Interrupt(
                interruptId,
                AguiInterruptConstants.TOOL_CALL_INTERRUPT_REASON,
                confirmation
                        ? "Tool '" + toolName + "' requires user confirmation before execution"
                        : "Tool '" + toolName + "' requires external execution",
                requestId,
                confirmation ? CONFIRM_RESPONSE_SCHEMA : null,
                null,
                metadata);
    }

    private List<AguiEvent> stepStarted(PublicEvent event) {
        String stepId = require(event.stepId(), "stepId");
        String runId = require(event.runId(), "runId");
        var key = runId + "\u0000" + stepId;
        // Delivery is at least once: a redelivered START, or one that arrives after the step
        // already finished, must not open a second STEP_STARTED on this connection.
        if (finishedSteps.contains(key) || !steps.add(key)) return List.of();
        return List.of(new AguiEvent.StepStarted(event.threadId(), runId, stepId));
    }

    private List<AguiEvent> stepEnded(PublicEvent event) {
        String stepId = require(event.stepId(), "stepId");
        String runId = require(event.runId(), "runId");
        var key = runId + "\u0000" + stepId;
        if (!finishedSteps.add(key)) return List.of();
        var result = new ArrayList<AguiEvent>();
        if (!steps.remove(key)) {
            // Reconnected mid-step: this connection never saw the start, but AG-UI requires
            // every STEP_FINISHED to follow a STEP_STARTED on the same connection.
            result.add(new AguiEvent.StepStarted(event.threadId(), runId, stepId));
        }
        result.add(new AguiEvent.StepFinished(event.threadId(), runId, stepId));
        return List.copyOf(result);
    }

    private List<AguiEvent> runEnded(PublicEvent event) {
        String status = event.data().path("status").asText();
        // A parked Run reports STOPPED before turn.waiting; that end is not terminal and must not
        // close the AG-UI stream. turn.waiting carries the interrupts.
        if ("STOPPED".equals(status)
                && PARKED_RUN_REASONS.contains(event.data().path("reason").asText()))
            return List.of();
        String runId = require(event.runId(), "runId");
        if (!finishedRuns.add(runId)) return List.of();
        var result = new ArrayList<AguiEvent>();
        closeReasoning(event.threadId(), runId, result);
        if ("FAILED".equals(status) || "LOST".equals(status)) {
            result.add(
                    new AguiEvent.RunError(
                            event.threadId(),
                            runId,
                            event.data().path("reason").asText("Durable Run failed"),
                            status));
            return List.copyOf(result);
        }
        result.add(
                new AguiEvent.RunFinished(
                        event.threadId(),
                        runId,
                        null,
                        "STOPPED".equals(status)
                                ? new AguiEvent.RunFinishedCancelledOutcome()
                                : new AguiEvent.RunFinishedSuccessOutcome()));
        return List.copyOf(result);
    }

    private List<AguiEvent> startMessage(String threadId, String runId, JsonNode data) {
        String messageId = data.required("messageId").asText();
        // Older live previews marked reasoning with a boolean flag; current agents emit a
        // dedicated thinking.delta instead. Keep the flag path for compatibility with stored
        // development data.
        if (data.path("reasoning").asBoolean(false)) {
            if (!reasoningMessages.add(messageId)) return List.of();
            deliveredReasoning.add(messageId);
            var result = new ArrayList<AguiEvent>();
            closeReasoning(threadId, runId, result);
            openReasoning = messageId;
            result.add(
                    new AguiEvent.ReasoningMessageStart(threadId, runId, messageId, "reasoning"));
            return List.copyOf(result);
        }
        if (!messages.add(messageId)) return List.of();
        messageText.put(messageId, new StringBuilder());
        return List.of(new AguiEvent.TextMessageStart(threadId, runId, messageId, "assistant"));
    }

    /** Opens or extends a live thinking bubble for one Step. */
    private List<AguiEvent> thinkingDelta(
            String threadId, String runId, String turnId, String stepId, JsonNode data) {
        String messageId = thinkingMessageId(turnId, stepId);
        String text = data.path("text").asText();
        var result = new ArrayList<AguiEvent>();
        if (!reasoningMessages.contains(messageId)) {
            closeReasoning(threadId, runId, result);
            reasoningMessages.add(messageId);
            deliveredReasoning.add(messageId);
            openReasoning = messageId;
            result.add(
                    new AguiEvent.ReasoningMessageStart(threadId, runId, messageId, "reasoning"));
        }
        reasoningText.computeIfAbsent(messageId, key -> new StringBuilder()).append(text);
        result.add(new AguiEvent.ReasoningMessageContent(threadId, runId, messageId, text));
        return List.copyOf(result);
    }

    /** Closes the open reasoning bubble; AG-UI requires it before the next visible output. */
    private void closeReasoning(String threadId, String runId, List<AguiEvent> result) {
        if (openReasoning == null) return;
        result.add(new AguiEvent.ReasoningMessageEnd(threadId, runId, openReasoning));
        // A model can keep thinking under the same id after a tool call; the next content must
        // open a fresh bubble instead of arriving without a start.
        reasoningMessages.remove(openReasoning);
        openReasoning = null;
    }

    private List<AguiEvent> messageDelta(String threadId, String runId, JsonNode data) {
        String messageId = data.required("messageId").asText();
        String text = data.path("text").asText();
        if (data.path("reasoning").asBoolean(false)) {
            // A committed copy already delivered the complete thinking; a later live delta is the
            // same reading, so emitting it would duplicate the bubble.
            if (committedReasoning.contains(messageId)) return List.of();
            var result = new ArrayList<AguiEvent>();
            if (!reasoningMessages.contains(messageId))
                result.addAll(startMessage(threadId, runId, data));
            reasoningText.computeIfAbsent(messageId, key -> new StringBuilder()).append(text);
            result.add(new AguiEvent.ReasoningMessageContent(threadId, runId, messageId, text));
            return List.copyOf(result);
        }
        var result = new ArrayList<AguiEvent>();
        closeReasoning(threadId, runId, result);
        if (!messages.contains(messageId)) result.addAll(startMessage(threadId, runId, data));
        messageText.get(messageId).append(text);
        result.add(new AguiEvent.TextMessageContent(threadId, runId, messageId, text));
        return List.copyOf(result);
    }

    private List<AguiEvent> message(PublicEvent event) {
        JsonNode message = event.data().required("message");
        if (!"assistant".equals(message.path("role").asText()) || event.runId() == null)
            return List.of();
        String messageId = event.data().required("messageId").asText();
        String text = text(message.required("content"));
        var result = new ArrayList<AguiEvent>();
        // The committed message carries the Step's reasoning, so replay restores the thinking
        // bubble in its original position instead of appending it after the answer.
        String thinking = thinking(message);
        if (!thinking.isEmpty() && event.stepId() != null) {
            String reasoningId = thinkingMessageId(event.turnId(), event.stepId());
            if (committedReasoning.add(reasoningId)) {
                deliveredReasoning.add(reasoningId);
                String preview =
                        reasoningText.containsKey(reasoningId)
                                ? reasoningText.get(reasoningId).toString()
                                : "";
                boolean opened = false;
                if (preview.isEmpty()) {
                    opened = true;
                } else if (thinking.startsWith(preview) && thinking.length() > preview.length()) {
                    result.add(
                            new AguiEvent.ReasoningMessageContent(
                                    event.threadId(),
                                    event.runId(),
                                    reasoningId,
                                    thinking.substring(preview.length())));
                } else if (!thinking.equals(preview)) {
                    closeReasoning(event.threadId(), event.runId(), result);
                    opened = true;
                }
                if (opened) {
                    reasoningMessages.add(reasoningId);
                    openReasoning = reasoningId;
                    result.add(
                            new AguiEvent.ReasoningMessageStart(
                                    event.threadId(), event.runId(), reasoningId, "reasoning"));
                    result.add(
                            new AguiEvent.ReasoningMessageContent(
                                    event.threadId(), event.runId(), reasoningId, thinking));
                }
            }
        }
        closeReasoning(event.threadId(), event.runId(), result);
        if (!messages.contains(messageId))
            result.addAll(startMessage(event.threadId(), event.runId(), event.data()));
        String preview = messageText.get(messageId).toString();
        if (text.startsWith(preview) && text.length() > preview.length())
            result.add(
                    new AguiEvent.TextMessageContent(
                            event.threadId(),
                            event.runId(),
                            messageId,
                            text.substring(preview.length())));
        else if (!text.equals(preview))
            result.add(
                    new AguiEvent.Custom(
                            event.threadId(),
                            event.runId(),
                            "agentscope.message_reconciled",
                            DurableJson.convert(message, Object.class)));
        result.add(new AguiEvent.TextMessageEnd(event.threadId(), event.runId(), messageId));
        messages.remove(messageId);
        messageText.remove(messageId);
        return List.copyOf(result);
    }

    private List<AguiEvent> toolArguments(String threadId, String runId, JsonNode data) {
        String callId = data.required("toolCallId").asText();
        String name = data.path("name").asText("");
        String text = data.path("text").asText();
        var delivered = deliveredToolArguments.computeIfAbsent(callId, key -> new StringBuilder());
        // Streamed fragments often carry a placeholder name (__fragment__) until the model emits
        // the real tool name. Starting the card here would pin that placeholder: the committed
        // tool.call.updated cannot rename an already-open tool call. Buffer the text instead and
        // flush it with the first real fragment, so the client receives the full prefix rather
        // than a mid-JSON tail that the committed copy cannot reconcile.
        if (name.isBlank() || name.startsWith("__")) {
            delivered.append(text);
            return List.of();
        }
        var result = new ArrayList<AguiEvent>();
        closeReasoning(threadId, runId, result);
        if (tools.add(callId)) {
            result.add(new AguiEvent.ToolCallStart(threadId, runId, callId, name));
            String prefix = delivered.toString();
            delivered.append(text);
            result.add(new AguiEvent.ToolCallArgs(threadId, runId, callId, prefix + text));
        } else {
            delivered.append(text);
            result.add(new AguiEvent.ToolCallArgs(threadId, runId, callId, text));
        }
        return List.copyOf(result);
    }

    private List<AguiEvent> tool(PublicEvent event) {
        if (event.runId() == null) return List.of();
        var data = event.data();
        if (data.path("applied").asBoolean() && !data.has("content")) return List.of();
        String callId = data.required("callId").asText();
        String status = data.required("status").asText();
        var result = new ArrayList<AguiEvent>();
        if ("REQUESTED".equals(status)) {
            // A duplicate committed request (live then replay, or reconnect replay) must not
            // emit a second END for a call whose START is already gone.
            if (!requestedToolCalls.add(callId)) return List.of();
            if (tools.add(callId))
                result.add(
                        new AguiEvent.ToolCallStart(
                                event.threadId(),
                                event.runId(),
                                callId,
                                data.path("name").asText("tool")));
            if (data.has("arguments")) {
                String committed = data.get("arguments").toString();
                StringBuilder delivered = deliveredToolArguments.get(callId);
                String already = delivered == null ? "" : delivered.toString();
                // Only append what the live stream has not already delivered. When the live
                // fragments already formed the complete value (possibly with different
                // whitespace), sending the committed copy would corrupt the client's JSON.
                String suffix;
                if (already.isEmpty()) suffix = committed;
                else if (committed.startsWith(already))
                    suffix = committed.substring(already.length());
                else suffix = "";
                if (!suffix.isEmpty())
                    result.add(
                            new AguiEvent.ToolCallArgs(
                                    event.threadId(), event.runId(), callId, suffix));
            }
            deliveredToolArguments.remove(callId);
            result.add(new AguiEvent.ToolCallEnd(event.threadId(), event.runId(), callId));
            // The tool card is now closed: do not let waiting()/runEnded() emit a second END for
            // the same call, which AG-UI clients reject as "no active tool call".
            tools.remove(callId);
        } else if (Set.of("SUCCEEDED", "FAILED", "CANCELLED", "DENIED", "UNKNOWN")
                .contains(status)) {
            boolean hasContent = data.hasNonNull("content");
            String content = hasContent ? data.get("content").toString() : status;
            Boolean delivered = toolResults.get(callId);
            // Deliver one terminal result per call. A second update may only replace a placeholder
            // that carried no content; it must never overwrite a real output.
            if (delivered != null && (delivered || !hasContent)) return List.of();
            toolResults.put(callId, hasContent);
            result.add(
                    new AguiEvent.ToolCallResult(
                            event.threadId(),
                            event.runId(),
                            callId,
                            content,
                            "tool",
                            callId + ":result"));
            tools.remove(callId);
        }
        return List.copyOf(result);
    }

    private static String text(JsonNode content) {
        var result = new StringBuilder();
        for (var block : content)
            if ("text".equals(block.path("type").asText()))
                result.append(block.path("text").asText());
        return result.toString();
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("AG-UI event requires " + name);
        return value;
    }

    /**
     * Renders a stopped model call's assembled partial as a closed text message. It shares the
     * Step's message id so it reconciles with the live preview instead of duplicating it: a
     * client that already showed the text only closes the bubble, while a reconnect that never
     * saw the deltas opens it from this committed fact.
     */
    private List<AguiEvent> stoppedPartial(PublicEvent event) {
        if (event.runId() == null) return List.of();
        var partial = event.data().path("partial");
        String text = partial.path("text").asText("");
        if (!partial.isObject() || text.isEmpty()) return List.of();
        String messageId = event.data().path("messageId").asText(null);
        if (messageId == null || messageId.isEmpty())
            messageId = "stopped:" + event.data().path("modelCallId").asText(event.eventId());
        var result = new ArrayList<AguiEvent>();
        closeReasoning(event.threadId(), event.runId(), result);
        if (!messages.contains(messageId))
            result.addAll(
                    startMessage(
                            event.threadId(),
                            event.runId(),
                            DurableJson.value(Map.of("messageId", messageId))));
        var previewText = messageText.get(messageId);
        String preview = previewText == null ? "" : previewText.toString();
        if (text.startsWith(preview) && text.length() > preview.length())
            result.add(
                    new AguiEvent.TextMessageContent(
                            event.threadId(),
                            event.runId(),
                            messageId,
                            text.substring(preview.length())));
        else if (!text.equals(preview))
            result.add(
                    new AguiEvent.TextMessageContent(
                            event.threadId(), event.runId(), messageId, text));
        result.add(new AguiEvent.TextMessageEnd(event.threadId(), event.runId(), messageId));
        messages.remove(messageId);
        messageText.remove(messageId);
        return List.copyOf(result);
    }

    /**
     * Concatenated thinking of one committed message, in order. Current agents move thinking out
     * of content into a dedicated {@code message.thinking} array; older stored data keeps it as
     * thinking blocks inside content. Read both so replay restores the bubble either way.
     */
    private static String thinking(JsonNode message) {
        var builder = new StringBuilder();
        JsonNode blocks = message.path("thinking");
        if (blocks.isArray()) for (var block : blocks) builder.append(block.asText(""));
        if (builder.length() == 0)
            for (var block : message.path("content"))
                if ("thinking".equals(block.path("type").asText()))
                    builder.append(block.path("thinking").asText(""));
        return builder.toString();
    }

    /** Same id live previews and committed replays use for a Step's reasoning bubble. */
    private static String thinkingMessageId(String turnId, String stepId) {
        return "thinking:" + DurableJson.hash(List.of(turnId, "thinking", stepId));
    }
}
