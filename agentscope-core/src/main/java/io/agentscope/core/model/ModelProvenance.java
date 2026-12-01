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

import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
        int cut = trimmed.length();
        int queryIdx = trimmed.indexOf('?');
        if (queryIdx >= 0 && queryIdx < cut) {
            cut = queryIdx;
        }
        int fragIdx = trimmed.indexOf('#');
        if (fragIdx >= 0 && fragIdx < cut) {
            cut = fragIdx;
        }
        return stripTrailingSlashes(trimmed.substring(0, cut).trim());
    }

    private static String normalizeEndpointPath(String endpointPath) {
        String trimmed = trimToNull(endpointPath);
        if (trimmed == null) {
            return null;
        }
        int cut = trimmed.length();
        int queryIdx = trimmed.indexOf('?');
        if (queryIdx >= 0 && queryIdx < cut) {
            cut = queryIdx;
        }
        int fragIdx = trimmed.indexOf('#');
        if (fragIdx >= 0 && fragIdx < cut) {
            cut = fragIdx;
        }
        String clean = stripTrailingSlashes(trimmed.substring(0, cut).trim());
        if (clean == null || clean.isEmpty()) {
            return null;
        }
        return clean.startsWith("/") ? clean : "/" + clean;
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
