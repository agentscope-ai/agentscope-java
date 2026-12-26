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
package io.agentscope.durable.agentscope;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadJournal.Observation;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Rebuilt from the native journal; commit a staged copy together with its public events. */
final class AgentScopeMessageEvents {
    record Output(EventInput durable, List<LiveEventInput> live) {
        private static final Output NONE = new Output(null, List.of());

        Output {
            live = List.copyOf(live);
        }

        static Output none() {
            return NONE;
        }

        static Output durable(EventInput event, LiveEventInput... live) {
            return new Output(event, List.of(live));
        }

        static Output live(LiveEventInput... events) {
            return new Output(null, List.of(events));
        }
    }

    private record Step(String messageId, String phase) {}

    private record Reference(String messageId, long attempt) {}

    private record Version(
            long attempt,
            long revision,
            String replyId,
            String completedHash,
            boolean textStarted) {}

    private final Map<String, Step> steps = new HashMap<>();
    private final Map<String, Reference> calls = new HashMap<>();
    private final Map<String, Reference> nativeMessages = new HashMap<>();
    private final Map<String, Version> versions = new HashMap<>();
    private final Map<String, String> collectors = new HashMap<>();

    private final boolean saveThinking;

    AgentScopeMessageEvents() {
        this(false);
    }

    AgentScopeMessageEvents(boolean saveThinking) {
        this.saveThinking = saveThinking;
    }

    AgentScopeMessageEvents(AgentScopeMessageEvents source) {
        this(source.saveThinking);
        steps.putAll(source.steps);
        calls.putAll(source.calls);
        nativeMessages.putAll(source.nativeMessages);
        versions.putAll(source.versions);
        collectors.putAll(source.collectors);
    }

    String messageId(String turnId, Msg message) {
        return messageId(turnId, message.getId());
    }

    String messageId(String turnId, String nativeId) {
        String key = nativeKey(turnId, nativeId);
        var reference = nativeMessages.get(key);
        return reference == null ? "message:" + key : reference.messageId();
    }

    /** Step message of a model call, or null when its request is not in this machine yet. */
    String stepMessageId(String modelCallId) {
        var reference = calls.get(modelCallId);
        return reference == null ? null : reference.messageId();
    }

    static String reasoningMessageId(String turnId, int iteration) {
        return "message:" + DurableJson.hash(List.of(turnId, "reasoning", iteration));
    }

    Output accept(JournalEvent event) {
        switch (event.type()) {
            case "step/start",
                    "step/phase",
                    "request/prepared",
                    "model/chunk",
                    "model/end",
                    "presentation/text",
                    "presentation/tool_arguments",
                    "message/assistant",
                    "run/output" -> {}
            default -> {
                return Output.none();
            }
        }
        var data = DurableJson.value(event.data());
        String stepId = data.path("stepId").asText();
        if ("step/start".equals(event.type())) {
            steps.put(
                    stepId,
                    new Step(
                            reasoningMessageId(event.turnId(), data.path("iteration").asInt()),
                            data.path("phase").asText()));
        } else if ("step/phase".equals(event.type()) && steps.containsKey(stepId)) {
            steps.put(stepId, new Step(steps.get(stepId).messageId(), data.path("phase").asText()));
        } else if ("request/prepared".equals(event.type())
                && "REASONING".equals(data.path("purpose").asText())
                && steps.containsKey(stepId)) {
            String id = steps.get(stepId).messageId();
            String callId = data.path("modelCallId").asText();
            // The collecting host re-enters the same queued model call. Its first presentation
            // delta advances the revision of the existing attempt.
            var previous = versions.get(id);
            var collecting = calls.get(callId);
            String priorCollector =
                    data.path("collecting").asBoolean()
                            ? collectors.put(callId, event.executionRunId())
                            : null;
            if (collecting != null
                    && collecting.messageId().equals(id)
                    && previous != null
                    && collecting.attempt() == previous.attempt()) {
                if (priorCollector != null && !priorCollector.equals(event.executionRunId()))
                    replayModel(callId);
                return Output.none();
            }
            long attempt = previous == null ? 1 : Math.addExact(previous.attempt(), 1);
            versions.put(id, new Version(attempt, 0, null, null, false));
            calls.put(callId, new Reference(id, attempt));
        } else if ("model/chunk".equals(event.type()) || "model/end".equals(event.type())) {
            var reference = calls.get(data.path("modelCallId").asText());
            var responseId =
                    "model/end".equals(event.type())
                            ? data.path("responseId")
                            : data.path("chunk").path("id");
            if (reference != null && responseId.isTextual())
                nativeMessages.put(nativeKey(event.turnId(), responseId.asText()), reference);
        } else if ("presentation/text".equals(event.type())
                || "presentation/tool_arguments".equals(event.type())) {
            return preview(
                    new Observation(
                            event.eventId(),
                            event.occurredAt(),
                            event.type(),
                            event.executionRunId(),
                            event.turnId(),
                            event.data()));
        } else if ("message/assistant".equals(event.type()) || "run/output".equals(event.type())) {
            Msg message =
                    JsonUtils.getJsonCodec().convertValue(event.data().get("message"), Msg.class);
            String id = messageId(event.turnId(), message);
            var publicMessage = AgentScopeMessages.output(message, id, saveThinking);
            if (publicMessage.content().isEmpty()
                    && publicMessage.thinking().isEmpty()
                    && (!message.hasContentBlocks(ToolUseBlock.class)
                            || "run/output".equals(event.type()))) return Output.none();
            String hash = DurableJson.hash(publicMessage);
            var version = versions.getOrDefault(id, new Version(0, 0, null, null, false));
            var reference = nativeMessages.get(nativeKey(event.turnId(), message.getId()));
            if (reference != null && reference.attempt() < version.attempt()) return Output.none();
            if (Objects.equals(hash, version.completedHash())) return Output.none();
            long revision =
                    version.completedHash() == null
                            ? version.revision()
                            : Math.addExact(version.revision(), 1);
            version =
                    new Version(
                            version.attempt(),
                            revision,
                            version.replyId(),
                            hash,
                            version.textStarted());
            versions.put(id, version);
            var output = payload(id, version, message.getTextContent());
            output.set("message", DurableJson.value(publicMessage));
            return Output.durable(event(event, "message.completed", output));
        }
        return Output.none();
    }

    void replayModel(String callId) {
        var reference = calls.get(callId);
        if (reference == null) return;
        var version = versions.get(reference.messageId());
        if (version != null && version.attempt() == reference.attempt()) {
            versions.put(
                    reference.messageId(),
                    new Version(
                            version.attempt(),
                            Math.addExact(version.revision(), 1),
                            null,
                            null,
                            false));
        }
    }

    Output preview(Observation observation) {
        var data = DurableJson.value(observation.data());
        var step = steps.get(data.path("stepId").asText());
        if (step == null || !"REASONING".equals(step.phase())) return Output.none();
        var version = versions.get(step.messageId());
        if (version == null || version.completedHash() != null) return Output.none();
        String replyId = data.path("replyId").asText();
        long revision = version.revision();
        boolean started = version.replyId() == null || !version.replyId().equals(replyId);
        // Replaying a committed model response can restart its presentation without another
        // model request. Replace the old partial output instead of appending it again.
        if (version.replyId() != null && !version.replyId().equals(replyId))
            revision = Math.addExact(revision, 1);
        boolean textStarted = !started && version.textStarted();
        version =
                new Version(
                        version.attempt(),
                        revision,
                        replyId,
                        null,
                        textStarted || "presentation/text".equals(observation.type()));
        versions.put(step.messageId(), version);
        if ("presentation/tool_arguments".equals(observation.type())) {
            var output = payload(step.messageId(), version, data.path("text").asText());
            if (data.hasNonNull("toolCallId")) output.set("toolCallId", data.get("toolCallId"));
            if (data.hasNonNull("name")) output.set("name", data.get("name"));
            return Output.live(live(observation, "", "tool.arguments.delta", output));
        }
        var output = payload(step.messageId(), version, data.path("text").asText());
        if (data.hasNonNull("blockId")) output.set("blockId", data.get("blockId"));
        if ("presentation/thinking".equals(observation.type()))
            return Output.live(live(observation, "", "thinking.delta", output));
        var delta = live(observation, "", "message.delta", output);
        if (textStarted) return Output.live(delta);
        var start = payload(step.messageId(), version, "");
        start.remove("text");
        return Output.live(live(observation, ":start", "message.started", start), delta);
    }

    private static String nativeKey(String turnId, String nativeId) {
        return DurableJson.hash(List.of(turnId, nativeId));
    }

    private static ObjectNode payload(String id, Version version, String text) {
        return (ObjectNode)
                DurableJson.value(
                        Map.of(
                                "messageId",
                                id,
                                "attempt",
                                version.attempt(),
                                "revision",
                                version.revision(),
                                "text",
                                text == null ? "" : text));
    }

    private static EventInput event(JournalEvent source, String type, ObjectNode data) {
        return new EventInput(
                source.eventId(),
                type,
                data,
                source.executionRunId(),
                (String) source.data().get("stepId"));
    }

    private static LiveEventInput live(
            Observation source, String suffix, String type, ObjectNode data) {
        return new LiveEventInput(
                source.eventId() + suffix,
                source.occurredAt(),
                type,
                data,
                source.runId(),
                (String) source.data().get("stepId"));
    }
}
