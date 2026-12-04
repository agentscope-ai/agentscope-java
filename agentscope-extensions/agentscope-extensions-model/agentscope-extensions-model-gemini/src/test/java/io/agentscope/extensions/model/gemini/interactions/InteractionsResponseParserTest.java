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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.interactions.InteractionStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.ServiceTier;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.Usage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.FinishReasons;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class InteractionsResponseParserTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testParsesThinkingTextToolUseAndMetadataInOrder() {
        Interaction interaction =
                Interaction.builder()
                        .id("ix_123")
                        .status(InteractionStatus.REQUIRES_ACTION)
                        .created("2026-11-30T00:00:00Z")
                        .updated("2026-11-30T00:00:01Z")
                        .serviceTier(ServiceTier.STANDARD)
                        .steps(
                                List.of(
                                        ThoughtStep.builder()
                                                .signature("sig_1")
                                                .summary(List.of(new TextContent("Checking ")))
                                                .build(),
                                        ThoughtStep.builder()
                                                .signature("sig_2")
                                                .summary(List.of(new TextContent("weather.")))
                                                .build(),
                                        ModelOutputStep.builder()
                                                .content(
                                                        List.of(
                                                                new TextContent("Calling "),
                                                                new TextContent("tool.")))
                                                .build(),
                                        FunctionCallStep.builder()
                                                .id("call_1")
                                                .name("get_weather")
                                                .arguments(Map.of("city", "Paris"))
                                                .build()))
                        .usage(
                                Usage.builder()
                                        .totalInputTokens(100)
                                        .totalToolUseTokens(25)
                                        .totalOutputTokens(40)
                                        .totalThoughtTokens(15)
                                        .totalCachedTokens(10)
                                        .build())
                        .build();

        ChatResponse response = InteractionsResponseParser.parse(interaction, Instant.now(), MODEL);

        assertEquals("ix_123", response.getId());
        assertEquals("requires_action", response.getFinishReason());
        assertEquals(
                "ix_123",
                response.getMetadata().get(GeminiInteractionsConstants.METADATA_INTERACTION_ID));
        assertEquals(
                "requires_action",
                response.getMetadata().get(GeminiInteractionsConstants.METADATA_STATUS));
        assertEquals(
                "standard",
                response.getMetadata().get(GeminiInteractionsConstants.METADATA_SERVICE_TIER));

        assertEquals(3, response.getContent().size());
        ThinkingBlock thinking =
                assertInstanceOf(ThinkingBlock.class, response.getContent().get(0));
        assertEquals("Checking weather.", thinking.getThinking());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thoughts =
                (List<Map<String, Object>>)
                        thinking.getMetadata().get(GeminiInteractionsConstants.METADATA_THOUGHTS);
        assertEquals(2, thoughts.size());
        assertEquals("sig_1", thoughts.get(0).get("signature"));
        assertEquals("Checking ", thoughts.get(0).get("summary"));
        assertEquals("sig_2", thoughts.get(1).get("signature"));

        TextBlock text = assertInstanceOf(TextBlock.class, response.getContent().get(1));
        assertEquals("Calling tool.", text.getText());

        ToolUseBlock tool = assertInstanceOf(ToolUseBlock.class, response.getContent().get(2));
        assertEquals("call_1", tool.getId());
        assertEquals("get_weather", tool.getName());
        assertEquals("Paris", tool.getInput().get("city"));
        assertEquals("{\"city\":\"Paris\"}", tool.getContent());

        ChatUsage usage = response.getUsage();
        assertEquals(125, usage.getInputTokens());
        assertEquals(55, usage.getOutputTokens());
        assertEquals(10, usage.getCachedTokens());
        assertEquals(15, usage.getReasoningTokens());
        assertEquals(25, usage.getToolUsePromptTokens());
    }

    @Test
    void testSummaryLessSignatureOnlyThoughtAndRequiresContinuationAndUsageDoubleCountGuard() {
        Interaction interaction =
                Interaction.builder()
                        .id("")
                        .status(InteractionStatus.REQUIRES_CONTINUATION)
                        .continuationToken("tok_abc")
                        .steps(
                                List.of(
                                        ThoughtStep.builder().signature("sig_only").build(),
                                        ModelOutputStep.builder()
                                                .content(List.of(new TextContent("Partial...")))
                                                .build()))
                        .usage(
                                Usage.builder()
                                        .totalInputTokens(125)
                                        .totalToolUseTokens(25)
                                        .totalOutputTokens(55)
                                        .totalThoughtTokens(15)
                                        .totalTokens(180)
                                        .build())
                        .build();

        ChatResponse response = InteractionsResponseParser.parse(interaction, Instant.now(), MODEL);

        assertNotNull(response.getId());
        assertFalse(
                response.getMetadata()
                        .containsKey(GeminiInteractionsConstants.METADATA_INTERACTION_ID));
        assertEquals("max_tokens", response.getFinishReason());
        assertTrue(
                FinishReasons.indicatesOutputLimit(
                        response.getFinishReason(), response.getMetadata()));
        assertEquals(
                "tok_abc",
                response.getMetadata()
                        .get(GeminiInteractionsConstants.METADATA_CONTINUATION_TOKEN));

        ThinkingBlock thinking =
                assertInstanceOf(ThinkingBlock.class, response.getContent().get(0));
        assertEquals("", thinking.getThinking());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thoughts =
                (List<Map<String, Object>>)
                        thinking.getMetadata().get(GeminiInteractionsConstants.METADATA_THOUGHTS);
        assertEquals("sig_only", thoughts.get(0).get("signature"));
        assertFalse(thoughts.get(0).containsKey("summary"));

        ChatUsage usage = response.getUsage();
        assertEquals(125, usage.getInputTokens());
        assertEquals(55, usage.getOutputTokens());
        assertEquals(180, usage.getTotalTokens());
    }

    @Test
    void testOutputTextFallbackAndFailedInteractionError() {
        Interaction fallback =
                Interaction.builder()
                        .status(InteractionStatus.COMPLETED)
                        .outputText("Fallback text")
                        .build();
        ChatResponse fallbackResponse =
                InteractionsResponseParser.parse(fallback, Instant.now(), MODEL);
        assertEquals(
                "Fallback text",
                assertInstanceOf(TextBlock.class, fallbackResponse.getContent().get(0)).getText());

        Interaction failed =
                Interaction.builder()
                        .status(InteractionStatus.FAILED)
                        .errors(List.of(new Error("safety_block", "Blocked by safety filter")))
                        .build();
        GeminiInteractionsModelException ex =
                assertThrows(
                        GeminiInteractionsModelException.class,
                        () -> InteractionsResponseParser.parse(failed, Instant.now(), MODEL));
        assertEquals("safety_block", ex.getErrorCode());
        assertFalse(ex.isRetryable());
    }
}
