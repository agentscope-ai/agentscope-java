/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable.codec.agentscope;

import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.journal.JournalEventCodecRegistry;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.SessionResources;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/** Required host continuation facts must be understood before their native prefix is restored. */
public final class DurableEventSchemas {
    public static final String START = "durable/finalization_started";
    public static final String END = "durable/finalization_completed";
    public static final String MODEL = "durable/finalization_model";
    public static final String QUEUED_MODEL = "durable/queued_model";
    public static final String MODEL_ACCEPTED = "durable/model_accepted";
    public static final String TOOL_POLICY = "durable/tool_policy";
    public static final String TOOL_NORMALIZED = "durable/tool_normalized";
    public static final String WAIT_RECONCILING = "durable/wait_reconciling";
    public static final String RESULT_METADATA = "durable/result_metadata";

    public static void register(JournalEventCodecRegistry registry) {
        registry.register(
                TOOL_POLICY,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            if (!(data.get("decisions") instanceof List<?> decisions)
                                    || decisions.isEmpty())
                                throw new IllegalArgumentException("Missing tool policy decisions");
                        },
                        (state, data) -> {}));
        registry.register(
                TOOL_NORMALIZED,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            text(data, "version");
                            text(data, "executionId");
                            text(data, "sourceDigest");
                            if (!(data.get("output") instanceof List<?>))
                                throw new IllegalArgumentException(
                                        "Missing normalized tool output");
                        },
                        (state, data) -> {}));
        registry.register(
                WAIT_RECONCILING,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            if (!(data.get("startedAt") instanceof Number)
                                    || !(data.get("attempt") instanceof Number)
                                    || !(data.get("pending") instanceof List<?>))
                                throw new IllegalArgumentException("Invalid reconciliation wait");
                        },
                        (state, data) -> {}));
        registry.register(
                RESULT_METADATA,
                new JournalEventCodecRegistry.Codec(data -> {}, (state, data) -> {}));
        registry.register(
                QUEUED_MODEL,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            if (!(data.get("request") instanceof Map<?, ?> request)
                                    || !(request.get("callId") instanceof String id)
                                    || id.isBlank()
                                    || !(data.get("fallback") instanceof Boolean)
                                    || !(data.get("iteration") instanceof Number iteration)
                                    || iteration.intValue() < 0)
                                throw new IllegalArgumentException("Invalid queued model request");
                        },
                        (state, data) -> {}));
        registry.register(
                MODEL_ACCEPTED,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            text(data, "modelCallId");
                            if (!(data.get("replyDeadline") instanceof Number deadline)
                                    || deadline.longValue() <= 0)
                                throw new IllegalArgumentException("Invalid model reply deadline");
                        },
                        (state, data) -> {}));
        registry.register(
                START,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            text(data, "id");
                            if (!(data.get("workspaceVersion") instanceof Map<?, ?>))
                                throw new IllegalArgumentException(
                                        "Missing finalization workspace version");
                            DurableJson.convert(
                                    DurableJson.value(data.get("workspaceVersion")),
                                    SessionResources.Version.class);
                            if (!(data.get("startedAt") instanceof Number at)
                                    || at.longValue() < 1
                                    || !(data.get("result") instanceof Map))
                                throw new IllegalArgumentException("Invalid finalization snapshot");
                            if (data.containsKey("stateJson")) text(data, "stateJson");
                            else if (!(data.get("checkpointRef") instanceof Map))
                                throw new IllegalArgumentException(
                                        "Missing finalization state reference");
                            text(data, "zone");
                            ZoneId.of((String) data.get("zone"));
                            if (!(data.get("executionPosition") instanceof Map))
                                throw new IllegalArgumentException("Missing execution position");
                            JsonUtils.getJsonCodec()
                                    .convertValue(
                                            data.get("executionPosition"),
                                            AgentExecutionPosition.class);
                        },
                        (state, data) -> {}));
        registry.register(
                END,
                new JournalEventCodecRegistry.Codec(data -> text(data, "id"), (state, data) -> {}));
        registry.register(
                MODEL,
                new JournalEventCodecRegistry.Codec(
                        data -> {
                            text(data, "frame");
                            text(data, "modelCallId");
                            text(data, "requestHash");
                            if (!(data.get("slot") instanceof Number slot)
                                    || slot.longValue() < 0
                                    || !((String) data.get("requestHash")).matches("[a-f0-9]{64}"))
                                throw new IllegalArgumentException(
                                        "Invalid finalization model identity");
                        },
                        (state, data) -> {}));
    }

    private DurableEventSchemas() {}

    private static class NativeRegistry {
        static final boolean READY = initialize();

        static boolean initialize() {
            register(JournalEventCodecRegistry.defaultRegistry());
            return true;
        }
    }

    public static void ensureRegistered() {
        if (!NativeRegistry.READY) throw new IllegalStateException("Native schemas unavailable");
    }

    private static void text(Map<String, Object> data, String key) {
        if (!(data.get(key) instanceof String text) || text.isBlank())
            throw new IllegalArgumentException("Missing continuation " + key);
    }
}
