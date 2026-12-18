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

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Shared interpretation of the free-form finish reason carried by {@link ChatResponse}.
 *
 * <p>Providers report termination with raw strings (for example {@code "stop"}, {@code "length"},
 * {@code "MAX_TOKENS"}), and some report no reason at all. {@link #normalize(String, Map)} maps
 * those raw values to the provider-agnostic {@link FinishedReason} vocabulary:
 *
 * <ul>
 *   <li>OpenAI Chat Completions and compatible providers: {@code "length"} is {@link
 *       FinishedReason#LENGTH}; {@code "content_filter"} and {@code "sensitive"} are {@link
 *       FinishedReason#CONTENT_FILTER}.
 *   <li>Anthropic: {@code "max_tokens"} and {@code "model_context_window_exceeded"} are {@link
 *       FinishedReason#LENGTH}; {@code "refusal"} is {@link FinishedReason#CONTENT_FILTER}.
 *   <li>Gemini: {@code "MAX_TOKENS"} and {@code "CONTINUATION"} are {@link
 *       FinishedReason#LENGTH}; safety, policy and recitation stop reasons ({@code "SAFETY"},
 *       {@code "BLOCKLIST"}, {@code "PROHIBITED_CONTENT"}, {@code "SPII"}, {@code
 *       "IMAGE_SAFETY"}, {@code "MODEL_ARMOR"}, {@code "RECITATION"}, {@code
 *       "IMAGE_RECITATION"}, {@code "IMAGE_PROHIBITED_CONTENT"}) are {@link
 *       FinishedReason#CONTENT_FILTER}.
 *   <li>OpenAI Responses: {@code "incomplete"} with {@code
 *       openai.response.incomplete_reason=max_output_tokens} in the response metadata is {@link
 *       FinishedReason#LENGTH}; the same metadata with {@code content_filter} is {@link
 *       FinishedReason#CONTENT_FILTER}.
 * </ul>
 *
 * <p>Matching is case-insensitive. Missing, blank and unrecognized values fall back to {@link
 * FinishedReason#COMPLETED}, so providers that do not report a reason keep working; {@link
 * FinishedReason#INTERRUPTED} is produced by cancellation, never by a provider string.
 */
public final class FinishReasons {

    private FinishReasons() {}

    /**
     * Normalizes a raw provider finish reason into the typed {@link FinishedReason} vocabulary.
     *
     * @param finishReason     the last reported finish reason, or {@code null} when none was
     * @param responseMetadata response metadata accompanying that report, or {@code null}
     * @return the normalized reason; never {@code null}
     */
    public static FinishedReason normalize(
            String finishReason, Map<String, Object> responseMetadata) {
        if (finishReason == null || finishReason.isBlank()) {
            return FinishedReason.COMPLETED;
        }
        switch (finishReason.toLowerCase(Locale.ROOT)) {
            // OpenAI Chat Completions and compatible providers report "length"; Anthropic
            // reports "max_tokens" or "model_context_window_exceeded"; Gemini reports
            // "MAX_TOKENS" or "CONTINUATION".
            case "length":
            case "max_tokens":
            case "model_context_window_exceeded":
            case "continuation":
                return FinishedReason.LENGTH;
            // OpenAI-family "content_filter"/"sensitive", Anthropic "refusal", and Gemini
            // safety/policy/recitation stop reasons.
            case "content_filter":
            case "sensitive":
            case "refusal":
            case "safety":
            case "blocklist":
            case "prohibited_content":
            case "spii":
            case "image_safety":
            case "model_armor":
            case "recitation":
            case "image_recitation":
            case "image_prohibited_content":
                return FinishedReason.CONTENT_FILTER;
            case "incomplete":
                // The OpenAI Responses API reports "incomplete" and names the cause in metadata;
                // only the output-token cause means truncation (for example a content filter
                // does not).
                String incompleteReason =
                        Objects.toString(
                                responseMetadata == null
                                        ? null
                                        : responseMetadata.get("openai.response.incomplete_reason"),
                                null);
                if ("max_output_tokens".equalsIgnoreCase(incompleteReason)) {
                    return FinishedReason.LENGTH;
                }
                if ("content_filter".equalsIgnoreCase(incompleteReason)) {
                    return FinishedReason.CONTENT_FILTER;
                }
                return FinishedReason.COMPLETED;
            default:
                return FinishedReason.COMPLETED;
        }
    }

    /**
     * Returns whether the reported termination means the output was cut short.
     *
     * @param finishReason     the last reported finish reason, or {@code null} when none was
     * @param responseMetadata response metadata accompanying that report, or {@code null}
     */
    public static boolean indicatesOutputLimit(
            String finishReason, Map<String, Object> responseMetadata) {
        return normalize(finishReason, responseMetadata) == FinishedReason.LENGTH;
    }
}
