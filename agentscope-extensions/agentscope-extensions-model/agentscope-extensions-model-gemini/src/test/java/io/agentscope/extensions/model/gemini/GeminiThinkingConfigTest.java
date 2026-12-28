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
package io.agentscope.extensions.model.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.ThinkingConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.gemini.formatter.GeminiChatFormatter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("Gemini thinkingConfig tests")
class GeminiThinkingConfigTest {

    private static GenerateContentConfig config(
            String modelName, GenerateOptions options, GenerateOptions defaultOptions) {
        GeminiChatModel.Builder builder =
                GeminiChatModel.builder().apiKey("test-key").modelName(modelName);
        if (defaultOptions != null) {
            builder.defaultOptions(defaultOptions);
        }
        return builder.build().buildGenerateContentConfig(null, options);
    }

    private static ThinkingConfig thinkingConfig(
            String modelName, GenerateOptions options, GenerateOptions defaultOptions) {
        return config(modelName, options, defaultOptions).thinkingConfig().orElse(null);
    }

    private static ThinkingConfig thinkingConfig(String modelName, GenerateOptions options) {
        return thinkingConfig(modelName, options, null);
    }

    @Test
    @DisplayName("Should omit thinkingConfig when no thinking option is set")
    void testNoThinkingOptionsOmitted() {
        assertNull(thinkingConfig("gemini-2.5-pro", GenerateOptions.builder().build()));
    }

    @Test
    @DisplayName("Should map includeThoughts directly")
    void testIncludeThoughtsMappedDirectly() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-2.5-pro", GenerateOptions.builder().includeThoughts(false).build());

        assertFalse(config.includeThoughts().orElseThrow());
        assertTrue(config.thinkingBudget().isEmpty());
        assertTrue(config.thinkingLevel().isEmpty());
    }

    @Test
    @DisplayName("Should map thinkingBudget without deriving another option")
    void testThinkingBudgetMappedDirectly() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-2.5-pro", GenerateOptions.builder().thinkingBudget(4096).build());

        assertEquals(4096, config.thinkingBudget().orElseThrow());
        assertTrue(config.includeThoughts().isEmpty());
        assertTrue(config.thinkingLevel().isEmpty());
    }

    @Test
    @DisplayName("Should map reasoningEffort to an uppercase thinking level")
    void testReasoningEffortMappedToThinkingLevel() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-4-argon",
                        GenerateOptions.builder().reasoningEffort("high").build());

        assertEquals("HIGH", config.thinkingLevel().orElseThrow().toString());
        assertTrue(config.includeThoughts().isEmpty());
        assertTrue(config.thinkingBudget().isEmpty());
    }

    @Test
    @DisplayName("Should map all thinking options together for non-Gemini-4 models")
    void testAllThinkingOptionsMappedTogether() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-2.5-pro",
                        GenerateOptions.builder()
                                .includeThoughts(true)
                                .thinkingBudget(2048)
                                .reasoningEffort("xhigh")
                                .build());

        assertTrue(config.includeThoughts().orElseThrow());
        assertEquals(2048, config.thinkingBudget().orElseThrow());
        assertEquals("XHIGH", config.thinkingLevel().orElseThrow().toString());
    }

    @Test
    @DisplayName("Should inherit thinking options from default options")
    void testDefaultOptionsInherited() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-4-argon",
                        null,
                        GenerateOptions.builder()
                                .includeThoughts(true)
                                .reasoningEffort("low")
                                .build());

        assertTrue(config.includeThoughts().orElseThrow());
        assertEquals("LOW", config.thinkingLevel().orElseThrow().toString());
    }

    @Test
    @DisplayName("Should let per-call options override default options")
    void testPerCallOptionsOverrideDefaults() {
        ThinkingConfig config =
                thinkingConfig(
                        "gemini-4-argon",
                        GenerateOptions.builder()
                                .includeThoughts(false)
                                .reasoningEffort("high")
                                .build(),
                        GenerateOptions.builder()
                                .includeThoughts(true)
                                .reasoningEffort("low")
                                .build());

        assertFalse(config.includeThoughts().orElseThrow());
        assertEquals("HIGH", config.thinkingLevel().orElseThrow().toString());
    }

    @Nested
    @DisplayName("Gemini 4 validation")
    class Gemini4ValidationTests {

        @Test
        @DisplayName("Should recognize all Gemini 4 family ids including qualified names")
        void testGemini4Detection() {
            for (String model :
                    new String[] {
                        "gemini-4-argon",
                        "gemini-4-carbon",
                        "gemini-4-hydrogen",
                        "gemini-4-neon",
                        "models/gemini-4-neon"
                    }) {
                assertTrue(GeminiChatModel.isGemini4Model(model), model);
            }
            assertFalse(GeminiChatModel.isGemini4Model("gemini-2.5-pro"));
            assertFalse(GeminiChatModel.isGemini4Model("gemini-4-carbon-unknown"));
            assertFalse(GeminiChatModel.isGemini4Model(null));
        }

        @Test
        @DisplayName("Should reject thinkingBudget on all Gemini 4 models")
        void testThinkingBudgetRejected() {
            for (String model :
                    new String[] {
                        "gemini-4-argon", "gemini-4-carbon", "gemini-4-hydrogen", "gemini-4-neon"
                    }) {
                IllegalArgumentException error =
                        assertThrows(
                                IllegalArgumentException.class,
                                () ->
                                        thinkingConfig(
                                                model,
                                                GenerateOptions.builder()
                                                        .thinkingBudget(1024)
                                                        .build()));
                assertTrue(error.getMessage().contains("thinking_budget"), model);
            }
        }

        @Test
        @DisplayName("Should allow xhigh only on hydrogen and neon")
        void testXhighRestrictedToHydrogenAndNeon() {
            assertEquals(
                    "XHIGH",
                    thinkingConfig(
                                    "gemini-4-hydrogen",
                                    GenerateOptions.builder().reasoningEffort("xhigh").build())
                            .thinkingLevel()
                            .orElseThrow()
                            .toString());
            assertEquals(
                    "XHIGH",
                    thinkingConfig(
                                    "gemini-4-neon",
                                    GenerateOptions.builder().reasoningEffort("XHIGH").build())
                            .thinkingLevel()
                            .orElseThrow()
                            .toString());

            for (String model : new String[] {"gemini-4-argon", "gemini-4-carbon"}) {
                IllegalArgumentException error =
                        assertThrows(
                                IllegalArgumentException.class,
                                () ->
                                        thinkingConfig(
                                                model,
                                                GenerateOptions.builder()
                                                        .reasoningEffort("xhigh")
                                                        .build()));
                assertTrue(error.getMessage().contains("thinking_level"), model);
            }
        }

        @Test
        @DisplayName("Should reject unsupported thinking levels on Gemini 4")
        void testInvalidThinkingLevelRejected() {
            IllegalArgumentException error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () ->
                                    thinkingConfig(
                                            "gemini-4-neon",
                                            GenerateOptions.builder()
                                                    .reasoningEffort("minimal")
                                                    .build()));
            assertTrue(error.getMessage().contains("low, medium, high, xhigh"));
        }

        @Test
        @DisplayName("Should clamp maxOutputTokens at 65536 on Gemini 4")
        void testMaxOutputTokensClamped() {
            GenerateContentConfig clamped =
                    config(
                            "gemini-4-argon",
                            GenerateOptions.builder().maxTokens(100_000).build(),
                            null);
            assertEquals(65536, clamped.maxOutputTokens().orElseThrow());

            GenerateContentConfig kept =
                    config(
                            "gemini-4-argon",
                            GenerateOptions.builder().maxTokens(4096).build(),
                            null);
            assertEquals(4096, kept.maxOutputTokens().orElseThrow());
        }

        @Test
        @DisplayName("Should strip sampling parameters on Gemini 4")
        void testSamplingParamsStripped() {
            GenerateContentConfig config =
                    config(
                            "gemini-4-hydrogen",
                            GenerateOptions.builder()
                                    .temperature(0.7)
                                    .topP(0.9)
                                    .topK(40)
                                    .seed(7L)
                                    .includeThoughts(true)
                                    .reasoningEffort("high")
                                    .build(),
                            null);

            assertTrue(config.temperature().isEmpty());
            assertTrue(config.topP().isEmpty());
            assertTrue(config.topK().isEmpty());
            assertEquals(7, config.seed().orElseThrow());
            assertTrue(config.thinkingConfig().orElseThrow().includeThoughts().orElseThrow());
            assertEquals(
                    "HIGH",
                    config.thinkingConfig().orElseThrow().thinkingLevel().orElseThrow().toString());
        }

        @Test
        void testCustomFormatterReceivesSanitizedOptionsAndKeepsItsConfig() {
            GeminiChatFormatter formatter =
                    new GeminiChatFormatter() {
                        @Override
                        public void applyOptions(
                                GenerateContentConfig.Builder builder,
                                GenerateOptions options,
                                GenerateOptions defaults) {
                            assertNull(defaults);
                            assertNull(options.getTemperature());
                            assertNull(options.getTopP());
                            assertNull(options.getTopK());
                            assertEquals(65536, options.getMaxTokens());
                            assertEquals("format-me", options.getAdditionalBodyParams().get("tag"));
                            assertEquals(7L, options.getSeed());
                            super.applyOptions(builder, options, defaults);
                            builder.responseMimeType("application/json");
                        }
                    };
            GeminiChatModel model =
                    GeminiChatModel.builder()
                            .apiKey("test-key")
                            .modelName("gemini-4-argon")
                            .formatter(formatter)
                            .defaultOptions(
                                    GenerateOptions.builder()
                                            .temperature(0.5)
                                            .topP(0.8)
                                            .topK(20)
                                            .seed(9L)
                                            .additionalBodyParam("tag", "format-me")
                                            .build())
                            .build();
            GenerateContentConfig config =
                    model.buildGenerateContentConfig(
                            null, GenerateOptions.builder().seed(7L).maxTokens(70_000).build());

            assertEquals("application/json", config.responseMimeType().orElseThrow());
            assertEquals(7, config.seed().orElseThrow());
            assertEquals(65536, config.maxOutputTokens().orElseThrow());
        }

        @Test
        @DisplayName("Should keep sampling parameters on non-Gemini-4 models")
        void testSamplingParamsKeptForLegacyModels() {
            GenerateContentConfig config =
                    config(
                            "gemini-2.5-pro",
                            GenerateOptions.builder()
                                    .temperature(0.7)
                                    .topP(0.9)
                                    .topK(40)
                                    .maxTokens(100_000)
                                    .build(),
                            null);

            assertEquals(0.7f, config.temperature().orElseThrow());
            assertEquals(0.9f, config.topP().orElseThrow());
            assertEquals(40.0f, config.topK().orElseThrow());
            assertEquals(100_000, config.maxOutputTokens().orElseThrow());
        }

        @Test
        @DisplayName("Should apply Gemini 4 validation to default options")
        void testDefaultOptionsValidated() {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            thinkingConfig(
                                    "gemini-4-argon",
                                    null,
                                    GenerateOptions.builder().thinkingBudget(1024).build()));
            assertEquals(
                    65536,
                    config(
                                    "gemini-4-argon",
                                    null,
                                    GenerateOptions.builder().maxTokens(70_000).build())
                            .maxOutputTokens()
                            .orElseThrow());
        }
    }
}
