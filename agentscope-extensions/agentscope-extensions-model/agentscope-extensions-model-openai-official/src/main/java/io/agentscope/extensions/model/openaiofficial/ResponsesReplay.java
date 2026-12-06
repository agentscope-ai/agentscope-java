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
package io.agentscope.extensions.model.openaiofficial;

import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openaiofficial.tool.ResponsesServerToolHelper;
import io.agentscope.extensions.model.openaiofficial.tool.ResponsesToolHelper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Provider-owned wire history; display blocks remain compatible with existing accumulators. */
final class ResponsesReplay {
    private static final Logger log = LoggerFactory.getLogger(ResponsesReplay.class);

    private ResponsesReplay() {}

    static void capture(
            Response response, List<ContentBlock> content, Map<String, Object> metadata) {
        if (!canCapture(response)) return;
        captureContent(response, content, metadata);
    }

    /** Validate optional capture before asking the full parser to inspect a stream terminal. */
    private static boolean canCapture(Response response) {
        boolean encrypted =
                response.output().stream()
                        .anyMatch(
                                item ->
                                        item.isReasoning()
                                                && item.asReasoning()
                                                        .encryptedContent()
                                                        .filter(value -> !value.isEmpty())
                                                        .isPresent());
        if (!encrypted || response.output().stream().anyMatch(item -> !supported(item)))
            return false;
        for (var item : response.output()) {
            if (item.isReasoning() && item.asReasoning()._summary().asKnown().isEmpty())
                return false;
            if (item.isFunctionCall()) {
                var call = item.asFunctionCall();
                if (call._name().asKnown().filter(name -> !name.isBlank()).isEmpty()
                        || call._callId().asKnown().filter(id -> !id.isBlank()).isEmpty()
                        || call._arguments()
                                .asKnown()
                                .filter(JsonUtils::isValidJsonObject)
                                .isEmpty()) return false;
            }
            if (ResponsesToolHelper.isClientToolSearch(item)
                    && item.asToolSearchCall().callId().filter(id -> !id.isBlank()).isEmpty())
                return false;
        }
        return true;
    }

    static void captureStream(
            Response response,
            String modelName,
            String text,
            String summary,
            String reasoningText,
            List<String> toolOrder,
            Map<String, Object> metadata) {
        if (!canCapture(response)) return;
        var content = ResponsesResponseParser.parseContent(response.output(), modelName);
        String terminalText =
                content.stream()
                        .filter(io.agentscope.core.message.TextBlock.class::isInstance)
                        .map(io.agentscope.core.message.TextBlock.class::cast)
                        .map(io.agentscope.core.message.TextBlock::getText)
                        .reduce("", String::concat);
        // Do not replace text actually delivered by the stream with a different terminal view.
        if (!text.equals(terminalText)) return;
        var projected = new ArrayList<ContentBlock>();
        var calls = new ArrayList<ToolUseBlock>();
        for (var block : content) {
            if (block instanceof ThinkingBlock thinking) {
                var thinkingMetadata = new HashMap<>(thinking.getMetadata());
                if (reasoningText.isEmpty())
                    thinkingMetadata.remove(OpenAIOfficialConstants.MD_REASONING_TEXT);
                else thinkingMetadata.put(OpenAIOfficialConstants.MD_REASONING_TEXT, reasoningText);
                projected.add(
                        ThinkingBlock.builder()
                                .thinking(summary)
                                .metadata(thinkingMetadata)
                                .build());
            } else if (block instanceof ToolUseBlock tool) calls.add(tool);
            else projected.add(block);
        }
        // Parallel argument deltas may arrive in a different order from output_index.
        // Match Core's delivered call order while keeping the original wire items separate.
        var ranks = new HashMap<String, Integer>();
        for (int index = 0; index < toolOrder.size(); index++)
            ranks.put(toolOrder.get(index), index);
        calls.sort(
                Comparator.comparingInt(
                        tool -> ranks.getOrDefault(tool.getId(), Integer.MAX_VALUE)));
        projected.addAll(calls);
        captureContent(response, projected, metadata);
    }

    private static void captureContent(
            Response response, List<ContentBlock> content, Map<String, Object> metadata) {
        // Do not restore an original malformed call that the agent would sanitize or reject.
        if (content.stream()
                .filter(ToolUseBlock.class::isInstance)
                .map(ToolUseBlock.class::cast)
                .anyMatch(
                        tool ->
                                !tool.isServerTool()
                                        && (tool.hasMalformedArguments()
                                                || !JsonUtils.isValidJsonObject(
                                                        tool.getContent())))) return;
        var msg = Msg.builder().role(MsgRole.ASSISTANT).content(content).build();
        var projection = projection(msg);
        List<String> items = response.output().stream().map(ResponsesReplay::encode).toList();
        metadata.put(
                OpenAIOfficialConstants.MD_RESPONSE_REPLAY,
                Map.of(
                        "version",
                        1,
                        "items",
                        items,
                        "itemsHash",
                        fingerprint(items),
                        "projection",
                        projection.wire(),
                        "serverResults",
                        projection.serverResults()));
    }

    static boolean hasSnapshot(Msg msg) {
        return msg.getMetadata() != null
                && msg.getMetadata().containsKey(OpenAIOfficialConstants.MD_RESPONSE_REPLAY);
    }

    static boolean replay(Msg msg, List<ResponseInputItem> destination) {
        if (!hasSnapshot(msg)) return false;
        Object value = msg.getMetadata().get(OpenAIOfficialConstants.MD_RESPONSE_REPLAY);
        if (!(value instanceof Map<?, ?> snapshot)
                || !(snapshot.get("version") instanceof Number version)
                || version.doubleValue() != 1D
                || !(snapshot.get("projection") instanceof String expected)
                || !(snapshot.get("serverResults") instanceof String expectedResults)
                || !(snapshot.get("items") instanceof List<?> raw)
                || raw.isEmpty()) {
            throw invalid("Malformed or unsupported Responses replay metadata", null);
        }
        // Older experimental v1 snapshots did not include this integrity field. Preserve their
        // readable format; newly captured snapshots also detect partial item-list corruption.
        if (snapshot.containsKey("itemsHash")
                && (!(snapshot.get("itemsHash") instanceof String hash)
                        || !hash.equals(fingerprint(raw)))) {
            throw invalid("Responses replay items do not match their integrity fingerprint", null);
        }
        var current = projection(msg);
        if (!expected.equals(current.wire()) || !expectedResults.equals(current.serverResults())) {
            log.debug(
                    "Assistant content changed; rebuilding Responses history without stale"
                            + " encrypted reasoning");
            return false;
        }
        // Stage all items before touching the caller's list; a corrupt entry must not partly
        // replay.
        var restored = new ArrayList<ResponseInputItem>();
        for (Object entry : raw) {
            if (!(entry instanceof String json))
                throw invalid("Invalid Responses replay item", null);
            try {
                ResponseOutputItem output =
                        ObjectMappers.jsonMapper().readValue(json, ResponseOutputItem.class);
                if (!supported(output)) throw invalid("Unsupported Responses replay item", null);
                restored.add(ObjectMappers.jsonMapper().readValue(json, ResponseInputItem.class));
            } catch (OpenAIOfficialModelException e) {
                throw e;
            } catch (Exception e) {
                throw invalid("Cannot restore Responses replay item", e);
            }
        }
        destination.addAll(restored);
        return true;
    }

    private static boolean supported(ResponseOutputItem item) {
        return item.isReasoning()
                || item.isFunctionCall()
                || (item.isMessage()
                        && "assistant".equals(item.asMessage()._role().asString().orElse(null)))
                || ResponsesToolHelper.isClientToolSearch(item)
                || ResponsesServerToolHelper.isSupportedServerToolItem(item);
    }

    private record Projection(String wire, String serverResults) {}

    private static Projection projection(Msg msg) {
        var items = new ArrayList<ResponseInputItem>();
        ResponsesRequestMapper.mapAssistantMessage(msg, items, false);
        var wire = new ArrayList<Object>();
        for (var item : items) {
            Map<String, Object> value = JsonUtils.getJsonCodec().fromJson(encode(item), Map.class);
            // Only the protocol's outer arguments field is encoded JSON. A field named
            // "arguments" inside the user's input is ordinary data and must stay a string.
            if (item.isFunctionCall()
                    && value.get("arguments") instanceof String arguments
                    && JsonUtils.isValidJsonObject(arguments)) {
                value.put("arguments", JsonUtils.getJsonCodec().fromJson(arguments, Object.class));
            }
            wire.add(value);
        }
        var validity = new ArrayList<Object>();
        var results = new ArrayList<Object>();
        if (msg.getContent() != null) {
            for (var block : msg.getContent()) {
                if (block instanceof ToolUseBlock tool) {
                    validity.add(
                            List.of(
                                    Objects.toString(tool.getId(), ""),
                                    tool.hasMalformedArguments()));
                } else if (block instanceof ToolResultBlock result && result.isServerTool()) {
                    results.add(
                            List.of(
                                    Objects.toString(result.getId(), ""),
                                    Objects.toString(result.getName(), ""),
                                    JsonUtils.getJsonCodec()
                                            .fromJson(
                                                    JsonUtils.getJsonCodec()
                                                            .toJson(result.getOutput()),
                                                    Object.class)));
                }
            }
        }
        // Core regroups blocks and inserts server results next to their calls. Compare the
        // normalized content, leaving the authoritative wire order in the captured item list.
        wire.sort(java.util.Comparator.comparing(ResponsesReplay::canonical));
        results.sort(java.util.Comparator.comparing(ResponsesReplay::canonical));
        var thinking = msg.getFirstContentBlock(ThinkingBlock.class);
        Object encrypted =
                thinking == null || thinking.getMetadata() == null
                        ? null
                        : thinking.getMetadata()
                                .get(OpenAIOfficialConstants.MD_REASONING_ENCRYPTED_CONTENT);
        Object reasoningText =
                thinking == null || thinking.getMetadata() == null
                        ? null
                        : thinking.getMetadata().get(OpenAIOfficialConstants.MD_REASONING_TEXT);
        return new Projection(
                fingerprint(
                        Map.of(
                                "items",
                                wire,
                                "validity",
                                validity,
                                "encrypted",
                                encrypted instanceof String text ? text : "",
                                "summary",
                                thinking == null
                                        ? ""
                                        : Objects.toString(thinking.getThinking(), ""),
                                "reasoningText",
                                reasoningText instanceof String rawText ? rawText : "")),
                fingerprint(results));
    }

    /** Keep guards fixed-size rather than persisting another copy of text and tool outputs. */
    private static String fingerprint(Object value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(canonical(value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String canonical(Object value) {
        return JsonUtils.getJsonCodec().toJson(normalize(value));
    }

    private static Object normalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            map.forEach(
                    (key, entry) -> {
                        sorted.put(key.toString(), normalize(entry));
                    });
            return sorted;
        }
        if (value instanceof List<?> list)
            return list.stream().map(ResponsesReplay::normalize).toList();
        return value;
    }

    private static String encode(Object item) {
        try {
            return ObjectMappers.jsonMapper().writeValueAsString(item);
        } catch (Exception e) {
            throw invalid("Cannot retain Responses replay item", e);
        }
    }

    private static OpenAIOfficialModelException invalid(String message, Throwable cause) {
        return new OpenAIOfficialModelException(message, cause, null);
    }
}
