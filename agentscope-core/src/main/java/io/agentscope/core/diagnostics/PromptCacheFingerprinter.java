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
package io.agentscope.core.diagnostics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds privacy-safe, request-positioned fingerprints of a finalized model request.
 *
 * <p>Only request-relevant content is hashed. Framework-generated message IDs, timestamps,
 * synthetic/reminder labels, and active tool-group names are deliberately excluded. Side
 * metadata kept for explanations is restricted to booleans and counts.
 */
final class PromptCacheFingerprinter {

    private static final int MODEL_OPTIONS_WEIGHT = 50;
    private static final List<String> REQUEST_METADATA_KEYS =
            List.of(
                    MessageMetadataKeys.CACHE_CONTROL,
                    PromptCacheMetadata.CACHE_CONTROL_PROJECTION,
                    MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS,
                    MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE,
                    MessageMetadataKeys.MODEL_PROVIDER,
                    MessageMetadataKeys.MODEL_NAME,
                    MessageMetadataKeys.MODEL_ENDPOINT,
                    MessageMetadataKeys.REASONING_REPLAY_RESET);
    private static final ObjectMapper CANONICAL_MAPPER =
            new ObjectMapper()
                    .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                    .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    PromptCacheSnapshot fingerprint(ModelCallInput input, int activeGroupCount) {
        List<PromptCacheSnapshot.Section> sections = new ArrayList<>();
        sections.add(
                section("model+options", modelOptionsPayload(input), MODEL_OPTIONS_WEIGHT, false));

        List<ToolSchema> tools = input.tools() == null ? List.of() : input.tools();
        for (int i = 0; i < tools.size(); i++) {
            ToolSchema tool = tools.get(i);
            int toolWeight = Math.max(0, canonicalJson(tool).length / 4);
            sections.add(section("tools[" + i + "].name", tool.getName(), 0, false));
            sections.add(section("tools[" + i + "].description", tool.getDescription(), 0, false));
            sections.add(
                    section(
                            "tools[" + i + "].parameters",
                            tool.getParameters(),
                            toolWeight,
                            false));
            sections.add(
                    section("tools[" + i + "].outputSchema", tool.getOutputSchema(), 0, false));
            sections.add(section("tools[" + i + "].strict", tool.getStrict(), 0, false));
            sections.add(
                    section("tools[" + i + "].deferLoading", tool.getDeferLoading(), 0, false));
            sections.add(section("tools[" + i + "].toolSearch", tool.isToolSearch(), 0, false));
        }

        List<Msg> messages = input.messages() == null ? List.of() : input.messages();
        int systemBlockCount = 0;
        int messageCount = 0;
        for (Msg msg : messages) {
            if (msg.getRole() == MsgRole.SYSTEM) {
                Map<String, Object> envelope = messageEnvelope(msg);
                List<ContentBlock> blocks = msg.getContent();
                if (blocks == null || blocks.isEmpty()) {
                    Map<String, Object> payload = new LinkedHashMap<>(envelope);
                    payload.put("content", List.of());
                    sections.add(
                            section(
                                    "system[" + systemBlockCount + "]",
                                    payload,
                                    0,
                                    isSynthetic(msg)));
                    systemBlockCount++;
                    continue;
                }
                for (ContentBlock block : blocks) {
                    Map<String, Object> payload = new LinkedHashMap<>(envelope);
                    payload.put("content", block);
                    int weight = Math.max(0, canonicalJson(block).length / 4);
                    sections.add(
                            section(
                                    "system[" + systemBlockCount + "]",
                                    payload,
                                    weight,
                                    isSynthetic(msg)));
                    systemBlockCount++;
                }
            }
        }

        for (Msg msg : messages) {
            if (msg.getRole() == MsgRole.SYSTEM) {
                continue;
            }
            Map<String, Object> payload = messagePayload(msg);
            int weight = Math.max(0, canonicalJson(payload).length / 4);
            sections.add(
                    section("messages[" + messageCount + "]", payload, weight, isSynthetic(msg)));
            messageCount++;
        }

        int totalWeight = sections.stream().mapToInt(PromptCacheSnapshot.Section::weight).sum();
        return new PromptCacheSnapshot(
                modelIdentity(input.model(), input.options()),
                sections,
                totalWeight,
                messageCount,
                tools.size(),
                activeGroupCount);
    }

    private static Map<String, Object> modelOptionsPayload(ModelCallInput input) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("provider", input.model().getClass().getName());
        payload.put("modelName", input.model().getModelName());
        GenerateOptions options = input.options();
        if (options != null) {
            put(payload, "optionsModelName", options.getModelName());
            put(payload, "baseUrl", options.getBaseUrl());
            put(payload, "endpointPath", options.getEndpointPath());
            put(payload, "stream", options.getStream());
            put(payload, "temperature", options.getTemperature());
            put(payload, "topP", options.getTopP());
            put(payload, "maxTokens", options.getMaxTokens());
            put(payload, "maxCompletionTokens", options.getMaxCompletionTokens());
            put(payload, "frequencyPenalty", options.getFrequencyPenalty());
            put(payload, "presencePenalty", options.getPresencePenalty());
            put(payload, "thinkingBudget", options.getThinkingBudget());
            put(payload, "includeThoughts", options.getIncludeThoughts());
            put(payload, "reasoningEffort", options.getReasoningEffort());
            put(payload, "toolChoice", options.getToolChoice());
            put(payload, "topK", options.getTopK());
            put(payload, "seed", options.getSeed());
            put(payload, "cacheControl", options.getCacheControl());
            put(payload, "parallelToolCalls", options.getParallelToolCalls());
            put(payload, "responseFormat", options.getResponseFormat());
            put(payload, "additionalBodyParams", options.getAdditionalBodyParams());
        }
        return payload;
    }

    private static String modelIdentity(Model model, GenerateOptions options) {
        return sha256(
                List.of(
                        model.getClass().getName(),
                        String.valueOf(model.getModelName()),
                        options == null ? "" : String.valueOf(options.getModelName()),
                        options == null ? "" : String.valueOf(options.getBaseUrl())));
    }

    private static Map<String, Object> messagePayload(Msg msg) {
        Map<String, Object> payload = messageEnvelope(msg);
        List<ContentBlock> content = msg.getContent();
        payload.put("content", content == null ? List.of() : content);
        return payload;
    }

    private static Map<String, Object> messageEnvelope(Msg msg) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", msg.getRole());
        put(payload, "name", msg.getName());
        Map<String, Object> requestMetadata = requestMetadata(msg);
        if (!requestMetadata.isEmpty()) {
            payload.put("requestMetadata", requestMetadata);
        }
        return payload;
    }

    private static Map<String, Object> requestMetadata(Msg msg) {
        Map<String, Object> metadata = msg.getMetadata();
        Map<String, Object> selected = new LinkedHashMap<>();
        for (String key : REQUEST_METADATA_KEYS) {
            Object value = metadata.get(key);
            if (value != null) {
                selected.put(key, value);
            }
        }
        return selected;
    }

    private static boolean isSynthetic(Msg msg) {
        return Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC));
    }

    private static void put(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private PromptCacheSnapshot.Section section(
            String label, Object value, int weight, boolean synthetic) {
        return new PromptCacheSnapshot.Section(label, sha256(value), weight, synthetic);
    }

    private static String sha256(Object value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(canonicalJson(value));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static byte[] canonicalJson(Object value) {
        try {
            return CANONICAL_MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not fingerprint model request content", e);
        }
    }
}
