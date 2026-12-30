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
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.extensions.model.openai.OpenAIClient;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIReasoningDetail;
import io.agentscope.extensions.model.openai.dto.OpenAIToolCall;
import io.agentscope.extensions.model.openai.exception.BadRequestException;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Request-local replay policy for provider/model-bound reasoning metadata in OpenAI-compatible
 * chat completions.
 *
 * <p>{@code reasoning_content} is portable plain-text thinking across OpenAI-compatible reasoning
 * models, whereas {@code reasoning_details}, {@code tool_calls[].function.thought_signature}
 * and server-side tool steps are model- and endpoint-bound. This policy strips bound metadata on
 * request-local DTO copies whenever provenance does not match the target model/endpoint or a prior
 * reset marker covers the message, leaving canonical {@link Msg} history unchanged.
 */
public final class OpenAIReasoningReplayPolicy {

    public static final String PROVIDER_OPENAI = "openai";

    private static final int HTTP_BAD_REQUEST = 400;
    private static final String INVALID_ENCRYPTED_CONTENT_CODE = "invalid_encrypted_content";
    private static final Set<String> VALID_REASONING_DETAIL_TYPES =
            Set.of("reasoning.text", "reasoning.summary", "reasoning.encrypted");

    private OpenAIReasoningReplayPolicy() {}

    /**
     * Computes the normalized OpenAI endpoint fingerprint, resolving a null or blank {@code
     * baseUrl} to {@link OpenAIClient#DEFAULT_BASE_URL_WITH_VERSION} so unset and explicit default
     * OpenAI endpoints match consistently.
     *
     * @param baseUrl raw base URL (null/blank resolves to the default OpenAI endpoint)
     * @return 16-character lowercase hex endpoint fingerprint
     */
    public static String endpointFingerprint(String baseUrl) {
        return endpointFingerprint(baseUrl, null);
    }

    /**
     * Computes the normalized OpenAI endpoint fingerprint for a base URL and optional custom
     * endpoint path, resolving a null or blank {@code baseUrl} to {@link
     * OpenAIClient#DEFAULT_BASE_URL_WITH_VERSION}.
     *
     * @param baseUrl raw base URL (null/blank resolves to the default OpenAI endpoint)
     * @param endpointPath optional custom endpoint path (may be null or blank)
     * @return 16-character lowercase hex endpoint fingerprint
     */
    public static String endpointFingerprint(String baseUrl, String endpointPath) {
        String effectiveBaseUrl =
                baseUrl == null || baseUrl.isBlank()
                        ? OpenAIClient.DEFAULT_BASE_URL_WITH_VERSION
                        : baseUrl;
        return ModelProvenance.endpointFingerprint(effectiveBaseUrl, endpointPath);
    }

    /**
     * Computes the normalized OpenAI endpoint fingerprint from effective generation options.
     *
     * @param options effective generation options (may be null)
     * @return 16-character lowercase hex endpoint fingerprint
     */
    public static String endpointFingerprint(GenerateOptions options) {
        if (options == null) {
            return endpointFingerprint(null, null);
        }
        return endpointFingerprint(options.getBaseUrl(), options.getEndpointPath());
    }

    /**
     * Returns whether model-bound reasoning metadata on {@code source} is eligible to be replayed
     * for {@code options}. When {@code options} omits {@code modelName}, provenance checking is
     * skipped (preserving legacy direct formatter invocations) unless {@code beforeResetMarker} is
     * {@code true} or {@code reasoning_details[].type} is invalid.
     *
     * @param source original AgentScope message
     * @param options effective generation options carrying target model and endpoint (may be null)
     * @param beforeResetMarker whether this message precedes the latest reset marker
     * @return {@code true} if provenance, reset boundaries, and reasoning detail types allow replay
     */
    public static boolean canReplayModelBoundReasoning(
            Msg source, GenerateOptions options, boolean beforeResetMarker) {
        if (source == null
                || source.getRole() != MsgRole.ASSISTANT
                || beforeResetMarker
                || !hasOnlyValidReasoningDetailTypes(source)) {
            return false;
        }
        String targetModel = options != null ? options.getModelName() : null;
        if (targetModel == null || targetModel.isBlank()) {
            return true;
        }
        String targetEndpoint = endpointFingerprint(options);
        return ModelProvenance.matches(source, PROVIDER_OPENAI, targetModel, targetEndpoint);
    }

    /**
     * Applies outbound replay gating to a freshly converted {@link OpenAIMessage} DTO without
     * mutating the source {@link Msg}.
     *
     * @param source original AgentScope message
     * @param outbound converted OpenAI message DTO
     * @param options effective generation options carrying target model and base URL (may be null)
     * @param beforeResetMarker whether this message precedes the latest reset marker
     */
    public static void applyOutboundPolicy(
            Msg source,
            OpenAIMessage outbound,
            GenerateOptions options,
            boolean beforeResetMarker) {
        if (source == null || outbound == null || source.getRole() != MsgRole.ASSISTANT) {
            return;
        }
        if (!canReplayModelBoundReasoning(source, options, beforeResetMarker)
                || !hasOnlyValidReasoningDetailTypes(outbound.getReasoningDetails())) {
            stripModelBoundReasoning(outbound);
        }
    }

    /**
     * Strips model-bound reasoning metadata from an outbound {@link OpenAIMessage} in place while
     * preserving {@code reasoning_content}, {@code content}, and tool call definitions.
     *
     * @param message outbound message DTO to sanitize
     */
    public static void stripModelBoundReasoning(OpenAIMessage message) {
        if (message == null) {
            return;
        }
        message.setReasoningDetails(null);
        message.setServerToolCalls(null);
        List<OpenAIToolCall> toolCalls = message.getToolCalls();
        if (toolCalls != null) {
            for (OpenAIToolCall toolCall : toolCalls) {
                if (toolCall == null) {
                    continue;
                }
                toolCall.setThoughtSignature(null);
                if (toolCall.getFunction() != null) {
                    toolCall.getFunction().setThoughtSignature(null);
                }
            }
        }
    }

    /**
     * Returns whether any outbound message carries model-bound reasoning metadata ({@code
     * reasoning_details}, server-side tool steps or tool call {@code thought_signature}).
     *
     * @param messages formatted outbound messages
     * @return {@code true} if stripping model-bound metadata would change at least one message
     */
    public static boolean hasModelBoundReasoning(List<OpenAIMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        for (OpenAIMessage message : messages) {
            if (hasModelBoundReasoning(message)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a request-local copy of {@code messages} with all model-bound reasoning metadata
     * stripped while leaving the input list and its DTOs untouched.
     *
     * @param messages formatted outbound messages
     * @return copied list without {@code reasoning_details} or {@code thought_signature}
     */
    public static List<OpenAIMessage> copyWithoutModelBoundReasoning(List<OpenAIMessage> messages) {
        if (messages == null) {
            return List.of();
        }
        List<OpenAIMessage> repaired = new ArrayList<>(messages.size());
        for (OpenAIMessage message : messages) {
            repaired.add(
                    hasModelBoundReasoning(message)
                            ? copyWithoutModelBoundReasoning(message)
                            : message);
        }
        return repaired;
    }

    /**
     * Classifies whether an error is a deterministic HTTP 400 rejection of replayed reasoning
     * metadata (such as {@code reasoning_details}, {@code thought_signature}, or thinking
     * signatures / encrypted reasoning).
     *
     * @param error failure thrown before first response output
     * @return {@code true} only for confirmed reasoning replay HTTP 400 rejections
     */
    public static boolean isReasoningReplayRejection(Throwable error) {
        OpenAIException openAiError = findBadRequest(error);
        if (openAiError == null) {
            return false;
        }
        String errorCode = openAiError.getErrorCode();
        if (errorCode != null && INVALID_ENCRYPTED_CONTENT_CODE.equalsIgnoreCase(errorCode)) {
            return true;
        }
        String raw =
                ((openAiError.getResponseBody() != null ? openAiError.getResponseBody() : "")
                                + " "
                                + (openAiError.getMessage() != null
                                        ? openAiError.getMessage()
                                        : ""))
                        .toLowerCase(Locale.ROOT);
        String plain = raw.replace("`", "");
        if (plain.contains(INVALID_ENCRYPTED_CONTENT_CODE)
                || plain.contains("reasoning_details")
                || plain.contains("thought_signature")
                || plain.contains("thoughtsignature")
                || plain.contains("signature in thinking block")
                || raw.contains("bound to a different conversation")
                || raw.contains("not created in this conversation")) {
            return true;
        }
        boolean mentionsThinking =
                plain.contains("thinking block")
                        || raw.contains("`thinking`")
                        || plain.contains("redacted_thinking");
        boolean mentionsSignatureFailure =
                plain.contains("invalid signature") || plain.contains("cannot be modified");
        if (mentionsThinking && mentionsSignatureFailure) {
            return true;
        }
        boolean mentionsEncrypted =
                plain.contains("encrypted content") || plain.contains("encrypted_content");
        boolean mentionsEncryptedFailure =
                plain.contains("could not be verified") || plain.contains("has expired");
        return mentionsEncrypted && mentionsEncryptedFailure;
    }

    private static boolean hasOnlyValidReasoningDetailTypes(Msg source) {
        ThinkingBlock thinking = source.getFirstContentBlock(ThinkingBlock.class);
        if (thinking == null || thinking.getMetadata() == null) {
            return true;
        }
        Object detailsObj = thinking.getMetadata().get(ThinkingBlock.METADATA_REASONING_DETAILS);
        if (!(detailsObj instanceof List<?> list) || list.isEmpty()) {
            return true;
        }
        for (Object item : list) {
            String type = extractReasoningDetailType(item);
            if (type == null || !VALID_REASONING_DETAIL_TYPES.contains(type)) {
                return false;
            }
        }
        return true;
    }

    private static String extractReasoningDetailType(Object item) {
        if (item instanceof OpenAIReasoningDetail detail) {
            return detail.getType();
        }
        if (item instanceof Map<?, ?> map) {
            Object rawType = map.get("type");
            return rawType instanceof String text ? text : null;
        }
        return null;
    }

    private static boolean hasOnlyValidReasoningDetailTypes(List<OpenAIReasoningDetail> details) {
        if (details == null || details.isEmpty()) {
            return true;
        }
        for (OpenAIReasoningDetail detail : details) {
            if (detail == null
                    || detail.getType() == null
                    || !VALID_REASONING_DETAIL_TYPES.contains(detail.getType())) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasModelBoundReasoning(OpenAIMessage message) {
        if (message == null || !"assistant".equals(message.getRole())) {
            return false;
        }
        if (message.getReasoningDetails() != null && !message.getReasoningDetails().isEmpty()) {
            return true;
        }
        if (message.getServerToolCalls() != null && !message.getServerToolCalls().isEmpty()) {
            return true;
        }
        List<OpenAIToolCall> toolCalls = message.getToolCalls();
        if (toolCalls != null) {
            for (OpenAIToolCall toolCall : toolCalls) {
                if (toolCall == null) {
                    continue;
                }
                if (toolCall.getThoughtSignature() != null
                        || (toolCall.getFunction() != null
                                && toolCall.getFunction().getThoughtSignature() != null)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static OpenAIMessage copyWithoutModelBoundReasoning(OpenAIMessage source) {
        OpenAIMessage copy = source.copy();
        stripModelBoundReasoning(copy);
        return copy;
    }

    private static OpenAIException findBadRequest(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof BadRequestException badRequest) {
                return badRequest;
            }
            if (cause instanceof OpenAIException openAi
                    && Integer.valueOf(HTTP_BAD_REQUEST).equals(openAi.getStatusCode())) {
                return openAi;
            }
        }
        return null;
    }
}
