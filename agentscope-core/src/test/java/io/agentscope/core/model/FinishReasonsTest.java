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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests the shared interpretation and normalization of raw provider finish reasons. */
class FinishReasonsTest {

    @Test
    void recognizesExplicitOutputLimitFinishReasons() {
        assertTrue(FinishReasons.indicatesOutputLimit("length", Map.of()));
        assertTrue(FinishReasons.indicatesOutputLimit("MAX_TOKENS", Map.of()));
        assertTrue(FinishReasons.indicatesOutputLimit("max_tokens", Map.of()));
        assertTrue(FinishReasons.indicatesOutputLimit("model_context_window_exceeded", Map.of()));
    }

    @Test
    void treatsOrdinaryFinishReasonsAsComplete() {
        assertFalse(FinishReasons.indicatesOutputLimit("stop", Map.of()));
        assertFalse(FinishReasons.indicatesOutputLimit("tool_calls", Map.of()));
        assertFalse(FinishReasons.indicatesOutputLimit(null, Map.of()));
        assertFalse(FinishReasons.indicatesOutputLimit("  ", Map.of()));
    }

    @Test
    void rejectsResponsesApiIncompleteOnlyForOutputTokenCause() {
        assertTrue(
                FinishReasons.indicatesOutputLimit(
                        "incomplete",
                        Map.of("openai.response.incomplete_reason", "max_output_tokens")));
        assertFalse(
                FinishReasons.indicatesOutputLimit(
                        "incomplete",
                        Map.of("openai.response.incomplete_reason", "content_filter")));
        assertFalse(FinishReasons.indicatesOutputLimit("incomplete", Map.of()));
        assertFalse(FinishReasons.indicatesOutputLimit("incomplete", null));
    }

    @Test
    void normalizesOpenAiFamilyFinishReasons() {
        assertEquals(FinishedReason.LENGTH, FinishReasons.normalize("length", Map.of()));
        assertEquals(
                FinishedReason.CONTENT_FILTER, FinishReasons.normalize("content_filter", Map.of()));
        assertEquals(FinishedReason.CONTENT_FILTER, FinishReasons.normalize("sensitive", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("stop", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("tool_calls", Map.of()));
        // Numeric provider codes (#1446) and unknown strings fall back to COMPLETED.
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("248044", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("something_new", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize(null, null));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("  ", null));
    }

    @Test
    void normalizesAnthropicFinishReasons() {
        assertEquals(FinishedReason.LENGTH, FinishReasons.normalize("max_tokens", Map.of()));
        assertEquals(
                FinishedReason.LENGTH,
                FinishReasons.normalize("model_context_window_exceeded", Map.of()));
        assertEquals(FinishedReason.CONTENT_FILTER, FinishReasons.normalize("refusal", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("end_turn", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("stop_sequence", Map.of()));
    }

    @Test
    void normalizesGeminiFinishReasons() {
        assertEquals(FinishedReason.LENGTH, FinishReasons.normalize("MAX_TOKENS", Map.of()));
        assertEquals(FinishedReason.LENGTH, FinishReasons.normalize("CONTINUATION", Map.of()));
        for (String reason :
                List.of(
                        "SAFETY",
                        "BLOCKLIST",
                        "PROHIBITED_CONTENT",
                        "SPII",
                        "IMAGE_SAFETY",
                        "MODEL_ARMOR",
                        "RECITATION",
                        "IMAGE_RECITATION",
                        "IMAGE_PROHIBITED_CONTENT")) {
            assertEquals(
                    FinishedReason.CONTENT_FILTER,
                    FinishReasons.normalize(reason, Map.of()),
                    reason);
        }
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("STOP", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("OTHER", Map.of()));
    }

    @Test
    void normalizesOpenAiResponsesFinishReasons() {
        assertEquals(
                FinishedReason.LENGTH,
                FinishReasons.normalize(
                        "incomplete",
                        Map.of("openai.response.incomplete_reason", "max_output_tokens")));
        assertEquals(
                FinishedReason.CONTENT_FILTER,
                FinishReasons.normalize(
                        "incomplete",
                        Map.of("openai.response.incomplete_reason", "content_filter")));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("incomplete", Map.of()));
        assertEquals(FinishedReason.COMPLETED, FinishReasons.normalize("completed", Map.of()));
    }

    @Test
    void chatResponseExposesNormalizedReasonWhileKeepingRawString() {
        ChatResponse response = ChatResponse.builder().finishReason("max_tokens").build();
        assertEquals("max_tokens", response.getFinishReason());
        assertEquals(FinishedReason.LENGTH, response.getFinishedReason());

        ChatResponse filtered =
                ChatResponse.builder()
                        .finishReason("incomplete")
                        .metadata(Map.of("openai.response.incomplete_reason", "content_filter"))
                        .build();
        assertEquals(FinishedReason.CONTENT_FILTER, filtered.getFinishedReason());

        assertEquals(FinishedReason.COMPLETED, ChatResponse.builder().build().getFinishedReason());
    }
}
