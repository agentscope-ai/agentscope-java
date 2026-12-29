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
package io.agentscope.core.model;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Helpers for recording and matching assistant message model provenance.
 *
 * <p>Provider-bound replay metadata (such as OpenAI-compatible {@code reasoning_details} and
 * {@code thought_signature}) is only valid when replayed to the same model transport, endpoint,
 * and model name. Endpoint URLs are normalized and hashed so raw internal hosts, credentials, or
 * query parameters are never stored in persisted message metadata.
 */
public final class ModelProvenance {

    private static final int FINGERPRINT_BYTES = 8;

    private ModelProvenance() {}

    /**
     * Builds an opaque fingerprint for a model endpoint base URL.
     *
     * @param baseUrl raw base URL (may be null or blank)
     * @return 16-character lowercase hex digest, or {@code null} if {@code baseUrl} is null/blank
     */
    public static String endpointFingerprint(String baseUrl) {
        return endpointFingerprint(baseUrl, null);
    }

    /**
     * Builds an opaque fingerprint for a model endpoint base URL and optional custom endpoint path.
     *
     * @param baseUrl raw base URL (may be null or blank)
     * @param endpointPath optional custom endpoint path (may be null or blank)
     * @return 16-character lowercase hex digest, or {@code null} if both inputs are null/blank
     */
    public static String endpointFingerprint(String baseUrl, String endpointPath) {
        String normalizedBase = normalizeEndpoint(baseUrl);
        String normalizedPath = normalizeEndpointPath(endpointPath);
        if (normalizedBase == null && normalizedPath == null) {
            return null;
        }
        String normalized =
                normalizedPath == null
                        ? normalizedBase
                        : (normalizedBase != null ? normalizedBase : "") + normalizedPath;
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(FINGERPRINT_BYTES * 2);
            for (int i = 0; i < FINGERPRINT_BYTES; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    /**
     * Builds an immutable provenance metadata map containing only non-blank entries.
     *
     * @param provider transport/provider identifier (e.g. {@code "openai"})
     * @param modelName requested model name
     * @param endpointFingerprint hashed endpoint fingerprint, or {@code null} for default endpoint
     * @return immutable metadata map
     */
    public static Map<String, Object> provenanceMetadata(
            String provider, String modelName, String endpointFingerprint) {
        Map<String, Object> metadata = new HashMap<>();
        String cleanProvider = trimToNull(provider);
        String cleanModel = trimToNull(modelName);
        String cleanEndpoint = trimToNull(endpointFingerprint);
        if (cleanProvider != null) {
            metadata.put(MessageMetadataKeys.MODEL_PROVIDER, cleanProvider);
        }
        if (cleanModel != null) {
            metadata.put(MessageMetadataKeys.MODEL_NAME, cleanModel);
        }
        if (cleanEndpoint != null) {
            metadata.put(MessageMetadataKeys.MODEL_ENDPOINT, cleanEndpoint);
        }
        return metadata.isEmpty() ? Map.of() : Collections.unmodifiableMap(metadata);
    }

    /**
     * Returns a copy of {@code response} with {@code extra} entries merged without overwriting
     * existing keys.
     *
     * @param response original chat response
     * @param extra metadata entries to attach
     * @return response with merged metadata, or the original instance if unchanged
     */
    public static ChatResponse attachMetadata(ChatResponse response, Map<String, Object> extra) {
        if (response == null || extra == null || extra.isEmpty()) {
            return response;
        }
        Map<String, Object> existing = response.getMetadata();
        Map<String, Object> merged = existing == null ? new HashMap<>() : new HashMap<>(existing);
        boolean changed = false;
        for (Map.Entry<String, Object> entry : extra.entrySet()) {
            if (entry.getValue() != null && !merged.containsKey(entry.getKey())) {
                merged.put(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (!changed) {
            return response;
        }
        return new ChatResponse(
                response.getId(),
                response.getContent(),
                response.getUsage(),
                merged,
                response.getFinishReason());
    }

    /**
     * Returns whether {@code msg} carries provenance matching the target transport, model name,
     * and endpoint fingerprint. Legacy messages without provenance return {@code false}.
     *
     * @param msg historical message
     * @param targetProvider target provider identifier (optional)
     * @param targetModel target model name
     * @param targetEndpoint target endpoint fingerprint (null represents default endpoint)
     * @return {@code true} only when recorded provenance matches the target
     */
    public static boolean matches(
            Msg msg, String targetProvider, String targetModel, String targetEndpoint) {
        String cleanTargetModel = trimToNull(targetModel);
        if (msg == null || msg.getMetadata() == null || cleanTargetModel == null) {
            return false;
        }
        Map<String, Object> metadata = msg.getMetadata();
        String sourceModel = asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_NAME));
        if (sourceModel == null || !sourceModel.equalsIgnoreCase(cleanTargetModel)) {
            return false;
        }
        String cleanTargetProvider = trimToNull(targetProvider);
        if (cleanTargetProvider != null) {
            String sourceProvider =
                    asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_PROVIDER));
            if (sourceProvider == null || !sourceProvider.equalsIgnoreCase(cleanTargetProvider)) {
                return false;
            }
        }
        String sourceEndpoint = asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_ENDPOINT));
        return Objects.equals(sourceEndpoint, trimToNull(targetEndpoint));
    }

    /**
     * Returns whether {@code msg} already records any model provenance metadata ({@link
     * MessageMetadataKeys#MODEL_PROVIDER}, {@link MessageMetadataKeys#MODEL_NAME}, or {@link
     * MessageMetadataKeys#MODEL_ENDPOINT}).
     *
     * @param msg message to inspect
     * @return {@code true} if any provenance metadata key is present and non-blank
     */
    public static boolean hasProvenance(Msg msg) {
        if (msg == null || msg.getMetadata() == null) {
            return false;
        }
        Map<String, Object> metadata = msg.getMetadata();
        return asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_PROVIDER)) != null
                || asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_NAME)) != null
                || asNonBlankString(metadata.get(MessageMetadataKeys.MODEL_ENDPOINT)) != null;
    }

    /**
     * Returns a request-local view of {@code messages} with declared pre-upgrade provenance
     * attached solely to untagged pending signed tool-call assistant messages in the active
     * unfinished tool-call turn.
     *
     * <p>This establishes a safe upgrade path when resuming a persisted pre-upgrade tool call on
     * the same model and endpoint without mutating canonical history or forwarding signatures to an
     * unrelated model:
     *
     * <ul>
     *   <li>Completed historical turns (when the latest assistant message has no {@link
     *       ToolUseBlock} or a newer user turn has started) are returned unchanged.
     *   <li>Messages already carrying any provenance key or covered by a {@link
     *       MessageMetadataKeys#REASONING_REPLAY_RESET} boundary are never modified.
     *   <li>Downstream replay gating still compares the backfilled provenance strictly against the
     *       target {@code (provider, modelName, endpointFingerprint)}, so routing the history to an
     *       unrelated model or endpoint strips the signatures as usual.
     * </ul>
     *
     * @param messages conversation history (never mutated)
     * @param provider declared pre-upgrade provider identifier (e.g. {@code "openai"})
     * @param modelName declared pre-upgrade model name
     * @param endpointFingerprint declared pre-upgrade endpoint fingerprint, or {@code null} for
     *     default endpoint
     * @return original {@code messages} if no untagged pending signed calls qualify, or an
     *     unmodifiable copy with provenance attached only to qualifying pending assistant messages
     */
    public static List<Msg> backfillPendingToolCallProvenance(
            List<Msg> messages, String provider, String modelName, String endpointFingerprint) {
        String cleanModel = trimToNull(modelName);
        if (messages == null || messages.isEmpty() || cleanModel == null) {
            return messages;
        }
        Map<String, Object> provenance =
                provenanceMetadata(provider, cleanModel, endpointFingerprint);
        if (provenance.isEmpty()) {
            return messages;
        }
        int lastAssistantIndex = lastAssistantIndex(messages);
        if (lastAssistantIndex < 0
                || !messages.get(lastAssistantIndex).hasContentBlocks(ToolUseBlock.class)) {
            return messages;
        }
        int lastRealUserIndex = lastRealUserBoundaryIndex(messages);
        if (lastRealUserIndex > lastAssistantIndex) {
            return messages;
        }
        int resetIndex = lastReasoningReplayResetIndex(messages);
        int start = Math.max(lastRealUserIndex + 1, Math.max(0, resetIndex));
        List<Msg> copy = null;
        for (int i = start; i <= lastAssistantIndex; i++) {
            Msg msg = messages.get(i);
            if (msg != null
                    && msg.getRole() == MsgRole.ASSISTANT
                    && !hasProvenance(msg)
                    && hasPendingSignedToolCall(msg)) {
                if (copy == null) {
                    copy = new ArrayList<>(messages);
                }
                copy.set(i, copyWithProvenance(msg, provenance));
            }
        }
        return copy == null ? messages : Collections.unmodifiableList(copy);
    }

    /**
     * Finds the index of the latest assistant message marked with {@link
     * MessageMetadataKeys#REASONING_REPLAY_RESET}.
     *
     * @param messages conversation history
     * @return last marked assistant index, or {@code -1} if none exists
     */
    public static int lastReasoningReplayResetIndex(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return -1;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg != null
                    && msg.getRole() == MsgRole.ASSISTANT
                    && msg.getMetadata() != null
                    && Boolean.TRUE.equals(
                            msg.getMetadata().get(MessageMetadataKeys.REASONING_REPLAY_RESET))) {
                return i;
            }
        }
        return -1;
    }

    private static int lastAssistantIndex(List<Msg> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg != null && msg.getRole() == MsgRole.ASSISTANT) {
                return i;
            }
        }
        return -1;
    }

    private static int lastRealUserBoundaryIndex(List<Msg> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (isRealUserBoundary(messages.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isRealUserBoundary(Msg msg) {
        if (msg == null || msg.getRole() != MsgRole.USER) {
            return false;
        }
        if (msg.hasContentBlocks(ToolResultBlock.class)) {
            return false;
        }
        Map<String, Object> metadata = msg.getMetadata();
        if (metadata != null
                && (Boolean.TRUE.equals(metadata.get(Msg.METADATA_SYNTHETIC))
                        || Boolean.TRUE.equals(
                                metadata.get(MessageMetadataKeys.STRUCTURED_OUTPUT_REMINDER)))) {
            return false;
        }
        return true;
    }

    private static boolean hasPendingSignedToolCall(Msg msg) {
        if (!msg.hasContentBlocks(ToolUseBlock.class)) {
            return false;
        }
        for (ToolUseBlock toolUse : msg.getContentBlocks(ToolUseBlock.class)) {
            if (toolUse != null && hasNonEmptySignature(toolUse.getMetadata())) {
                return true;
            }
        }
        for (ThinkingBlock thinking : msg.getContentBlocks(ThinkingBlock.class)) {
            if (thinking != null && hasNonEmptyReasoningDetails(thinking.getMetadata())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonEmptySignature(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        Object signature = metadata.get(ToolUseBlock.METADATA_THOUGHT_SIGNATURE);
        if (signature instanceof String text) {
            return !text.isBlank();
        }
        if (signature instanceof byte[] bytes) {
            return bytes.length > 0;
        }
        return false;
    }

    private static boolean hasNonEmptyReasoningDetails(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        Object details = metadata.get(ThinkingBlock.METADATA_REASONING_DETAILS);
        return details instanceof List<?> list && !list.isEmpty();
    }

    private static Msg copyWithProvenance(Msg msg, Map<String, Object> provenance) {
        Map<String, Object> existing = msg.getMetadata();
        Map<String, Object> merged = existing == null ? new HashMap<>() : new HashMap<>(existing);
        for (Map.Entry<String, Object> entry : provenance.entrySet()) {
            if (entry.getValue() != null) {
                merged.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
        if (msg instanceof AssistantMessage) {
            return AssistantMessage.builder()
                    .id(msg.getId())
                    .name(msg.getName())
                    .content(msg.getContent())
                    .metadata(merged)
                    .timestamp(msg.getTimestamp())
                    .usage(msg.getUsage())
                    .build();
        }
        return msg.withMetadata(merged);
    }

    private static String normalizeEndpoint(String baseUrl) {
        String trimmed = trimToNull(baseUrl);
        if (trimmed == null) {
            return null;
        }
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() != null && uri.getHost() != null) {
                String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
                String host = uri.getHost().toLowerCase(Locale.ROOT);
                int port = uri.getPort();
                String path = stripTrailingSlashes(uri.getRawPath());
                StringBuilder normalized = new StringBuilder();
                normalized.append(scheme).append("://").append(host);
                if (port > 0) {
                    normalized.append(':').append(port);
                }
                if (path != null && !path.isEmpty()) {
                    normalized.append(path);
                }
                return normalized.toString();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to stripping query/fragment and trailing slashes below.
        }
        return stripQueryFragmentAndTrailingSlashes(trimmed);
    }

    private static String normalizeEndpointPath(String endpointPath) {
        String trimmed = trimToNull(endpointPath);
        if (trimmed == null) {
            return null;
        }
        String clean = stripQueryFragmentAndTrailingSlashes(trimmed);
        if (clean == null || clean.isEmpty()) {
            return null;
        }
        return clean.startsWith("/") ? clean : "/" + clean;
    }

    private static String stripQueryFragmentAndTrailingSlashes(String value) {
        int cut = value.length();
        int queryIdx = value.indexOf('?');
        if (queryIdx >= 0 && queryIdx < cut) {
            cut = queryIdx;
        }
        int fragIdx = value.indexOf('#');
        if (fragIdx >= 0 && fragIdx < cut) {
            cut = fragIdx;
        }
        return stripTrailingSlashes(value.substring(0, cut).trim());
    }

    private static String stripTrailingSlashes(String value) {
        if (value == null) {
            return null;
        }
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String asNonBlankString(Object value) {
        return value instanceof String text ? trimToNull(text) : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
