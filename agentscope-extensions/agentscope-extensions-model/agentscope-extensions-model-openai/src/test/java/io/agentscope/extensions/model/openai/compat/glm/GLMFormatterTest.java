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
package io.agentscope.extensions.model.openai.compat.glm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIStreamOptions;
import io.agentscope.extensions.model.openai.dto.OpenAITool;
import io.agentscope.extensions.model.openai.dto.OpenAIToolFunction;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link GLMFormatter}.
 *
 * <p>Tests verify Zhipu GLM-specific requirements per the latest official API reference:
 * <ul>
 *   <li>At least one user message is required (error 1214 otherwise)</li>
 *   <li>Does NOT support name parameter in messages</li>
 *   <li>Only supports "auto" for tool_choice, while ToolChoice.None removes tools</li>
 *   <li>Does NOT support strict parameter in tool definitions</li>
 *   <li>Does NOT support frequency_penalty / presence_penalty</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("GLMFormatter (compat.glm) Unit Tests")
class GLMFormatterTest {

    private GLMFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new GLMFormatter();
    }

    @Nested
    @DisplayName("supportsStrict Tests")
    class SupportsStrictTests {

        @Test
        @DisplayName("supportsStrict should return false")
        void testSupportsStrictReturnsFalse() {
            assertFalse(formatter.supportsStrict());
        }

        @Test
        @DisplayName("applyTools should not include strict parameter")
        void testApplyToolsWithoutStrict() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();

            ToolSchema tool =
                    ToolSchema.builder()
                            .name("test_tool")
                            .description("Test tool")
                            .strict(true)
                            .build();

            formatter.applyTools(request, List.of(tool));

            assertNotNull(request.getTools());
            assertEquals(1, request.getTools().size());
            // Strict should not be set because GLM doesn't support it
            assertNull(request.getTools().get(0).getFunction().getStrict());
        }
    }

    @Nested
    @DisplayName("ensureUserMessage Tests")
    class EnsureUserMessageTests {

        @Test
        @DisplayName("Should return unchanged if user message exists")
        void testReturnUnchangedWithUserMessage() {
            List<OpenAIMessage> messages =
                    List.of(OpenAIMessage.builder().role("user").content("Hello").build());

            List<OpenAIMessage> result = GLMFormatter.ensureUserMessage(messages);

            assertEquals(1, result.size());
            assertEquals("Hello", result.get(0).getContentAsString());
        }

        @Test
        @DisplayName("Should add placeholder user message if no user message")
        void testAddPlaceholderIfNoUserMessage() {
            List<OpenAIMessage> messages =
                    List.of(
                            OpenAIMessage.builder()
                                    .role("system")
                                    .content("You are helpful")
                                    .build(),
                            OpenAIMessage.builder().role("assistant").content("Hello!").build());

            List<OpenAIMessage> result = GLMFormatter.ensureUserMessage(messages);

            assertEquals(3, result.size());
            // Last message should be the placeholder user message
            assertEquals("user", result.get(2).getRole());
            assertEquals("", result.get(2).getContentAsString());
        }

        @Test
        @DisplayName("Should add placeholder for empty message list")
        void testAddPlaceholderForEmptyList() {
            List<OpenAIMessage> messages = List.of();

            List<OpenAIMessage> result = GLMFormatter.ensureUserMessage(messages);

            assertEquals(1, result.size());
            assertEquals("user", result.get(0).getRole());
            assertEquals("", result.get(0).getContentAsString());
        }

        @Test
        @DisplayName("Should detect user message in mixed conversation")
        void testDetectUserInMixedConversation() {
            List<OpenAIMessage> messages =
                    List.of(
                            OpenAIMessage.builder().role("system").content("System prompt").build(),
                            OpenAIMessage.builder().role("user").content("User question").build(),
                            OpenAIMessage.builder()
                                    .role("assistant")
                                    .content("Assistant response")
                                    .build());

            List<OpenAIMessage> result = GLMFormatter.ensureUserMessage(messages);

            // No additional message needed
            assertEquals(3, result.size());
        }
    }

    @Nested
    @DisplayName("applyGLMToolChoice Tests")
    class ApplyGLMToolChoiceTests {

        private OpenAIRequest createRequestWithTools() {
            OpenAIToolFunction function = new OpenAIToolFunction();
            function.setName("test_tool");
            OpenAITool tool = new OpenAITool();
            tool.setFunction(function);
            tool.setType("function");

            return OpenAIRequest.builder()
                    .model("glm-4.7")
                    .messages(List.of())
                    .tools(List.of(tool))
                    .build();
        }

        @Test
        @DisplayName("Should set tool_choice to auto for Auto")
        void testToolChoiceAuto() {
            OpenAIRequest request = createRequestWithTools();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.Auto());

            assertEquals("auto", request.getToolChoice());
        }

        @Test
        @DisplayName("Should remove tools for None")
        void testToolChoiceNoneRemovesTools() {
            OpenAIRequest request = createRequestWithTools();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.None());

            assertNull(request.getTools());
            assertNull(request.getToolChoice());
        }

        @Test
        @DisplayName("Should degrade Required to auto")
        void testToolChoiceRequiredDegradesToAuto() {
            OpenAIRequest request = createRequestWithTools();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.Required());

            assertEquals("auto", request.getToolChoice());
        }

        @Test
        @DisplayName("Should degrade Specific to auto")
        void testToolChoiceSpecificDegradesToAuto() {
            OpenAIRequest request = createRequestWithTools();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.Specific("test_tool"));

            assertEquals("auto", request.getToolChoice());
        }

        @Test
        @DisplayName("Should not set tool_choice if no tools")
        void testNoToolChoiceWithoutTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.Auto());

            assertNull(request.getToolChoice());
        }

        @Test
        @DisplayName("Should not set tool_choice if tools list is empty")
        void testNoToolChoiceWithEmptyTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder()
                            .model("glm-4.7")
                            .messages(List.of())
                            .tools(List.of())
                            .build();

            GLMFormatter.applyGLMToolChoice(request, new ToolChoice.Auto());

            assertNull(request.getToolChoice());
        }

        @Test
        @DisplayName("Should handle null toolChoice")
        void testNullToolChoice() {
            OpenAIRequest request = createRequestWithTools();

            GLMFormatter.applyGLMToolChoice(request, null);

            assertEquals("auto", request.getToolChoice());
        }
    }

    @Nested
    @DisplayName("applyOptions Tests")
    class ApplyOptionsTests {

        @Test
        @DisplayName("Should strip frequency_penalty and presence_penalty")
        void testStripUnsupportedPenalties() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .temperature(0.7)
                            .topP(0.9)
                            .frequencyPenalty(0.5)
                            .presencePenalty(0.5)
                            .build();

            formatter.applyOptions(request, options, null);

            assertEquals(0.7, request.getTemperature());
            assertEquals(0.9, request.getTopP());
            assertNull(request.getFrequencyPenalty());
            assertNull(request.getPresencePenalty());
        }

        @Test
        @DisplayName("Should keep supported options untouched")
        void testKeepSupportedOptions() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder().temperature(0.7).maxTokens(1024).build();

            formatter.applyOptions(request, options, null);

            assertEquals(0.7, request.getTemperature());
            assertEquals(1024, request.getMaxTokens());
            assertNull(request.getFrequencyPenalty());
            assertNull(request.getPresencePenalty());
        }

        @Test
        @DisplayName("Should strip thinking_budget")
        void testStripThinkingBudget() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().thinkingBudget(2048).build();

            formatter.applyOptions(request, options, null);

            assertNull(request.getThinkingBudget());
        }

        @Test
        @DisplayName("Should strip stream_options from streaming requests")
        void testStripStreamOptions() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).stream(true)
                            .streamOptions(new OpenAIStreamOptions(true))
                            .build();

            formatter.applyOptions(request, GenerateOptions.builder().build(), null);

            assertNull(request.getStreamOptions());
        }

        @Test
        @DisplayName("Should map max_completion_tokens to max_tokens")
        void testMapMaxCompletionTokensToMaxTokens() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().maxCompletionTokens(4096).build();

            formatter.applyOptions(request, options, null);

            assertEquals(4096, request.getMaxTokens());
            assertNull(request.getMaxCompletionTokens());
        }

        @Test
        @DisplayName("max_tokens should take precedence over max_completion_tokens")
        void testMaxTokensTakesPrecedence() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder().maxTokens(1024).maxCompletionTokens(4096).build();

            formatter.applyOptions(request, options, null);

            assertEquals(1024, request.getMaxTokens());
            assertNull(request.getMaxCompletionTokens());
        }

        @Test
        @DisplayName("Should clamp temperature above 1.0 to the GLM range")
        void testClampTemperatureAboveRange() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            // OpenAI allows temperature up to 2.0, GLM only up to 1.0
            GenerateOptions options = GenerateOptions.builder().temperature(1.5).build();

            formatter.applyOptions(request, options, null);

            assertEquals(1.0, request.getTemperature());
        }

        @Test
        @DisplayName("Should clamp negative temperature to 0")
        void testClampNegativeTemperature() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().temperature(-0.5).build();

            formatter.applyOptions(request, options, null);

            assertEquals(0.0, request.getTemperature());
        }

        @Test
        @DisplayName("Should clamp top_p to the GLM range [0.01, 1.0]")
        void testClampTopP() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().topP(0.001).build();

            formatter.applyOptions(request, options, null);

            assertEquals(0.01, request.getTopP());
        }
    }

    @Nested
    @DisplayName("Thinking version gating Tests")
    class ThinkingVersionGatingTests {

        @Test
        @DisplayName("Should resolve thinking support by GLM version")
        void testThinkingSupportByVersion() {
            assertEquals(
                    GLMFormatter.ThinkingSupport.UNSUPPORTED,
                    GLMFormatter.thinkingSupport("glm-4.4"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.UNSUPPORTED,
                    GLMFormatter.thinkingSupport("glm-4-flash"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.UNSUPPORTED,
                    GLMFormatter.thinkingSupport("glm-3-turbo"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.OPTIONAL, GLMFormatter.thinkingSupport("glm-4.5"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.OPTIONAL, GLMFormatter.thinkingSupport("glm-4.7"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.OPTIONAL, GLMFormatter.thinkingSupport("glm-5.2"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.REQUIRED, GLMFormatter.thinkingSupport("glm-5.3"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.REQUIRED, GLMFormatter.thinkingSupport("glm-5.4"));
            assertEquals(
                    GLMFormatter.ThinkingSupport.OPTIONAL,
                    GLMFormatter.thinkingSupport("glm-custom"));
            assertEquals(GLMFormatter.ThinkingSupport.OPTIONAL, GLMFormatter.thinkingSupport(null));
        }

        @Test
        @DisplayName("Should gate reasoning_effort at GLM-5.2")
        void testReasoningEffortVersionGate() {
            assertFalse(GLMFormatter.acceptsReasoningEffort("glm-4.7"));
            assertFalse(GLMFormatter.acceptsReasoningEffort("glm-5.1"));
            assertFalse(GLMFormatter.acceptsReasoningEffort("glm-custom"));
            assertFalse(GLMFormatter.acceptsReasoningEffort(null));
            assertTrue(GLMFormatter.acceptsReasoningEffort("glm-5.2"));
            assertTrue(GLMFormatter.acceptsReasoningEffort("glm-5.3"));
            assertTrue(GLMFormatter.acceptsReasoningEffort("glm-6.0"));
        }

        @Test
        @DisplayName("Should strip thinking and reasoning_effort on models before GLM-4.5")
        void testUnsupportedStripsThinkingAndReasoningEffort() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.4").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("thinking", Map.of("type", "enabled"))
                            .reasoningEffort("high")
                            .build();

            formatter.applyOptions(request, options, null);

            assertTrue(request.getExtraParams() == null || request.getExtraParams().isEmpty());
            assertNull(request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should keep thinking on optional models and strip old reasoning_effort")
        void testOptionalKeepsThinkingStripsOldReasoningEffort() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("thinking", Map.of("type", "disabled"))
                            .reasoningEffort("high")
                            .build();

            formatter.applyOptions(request, options, null);

            assertEquals(Map.of("type", "disabled"), request.getExtraParams().get("thinking"));
            assertNull(request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should keep reasoning_effort from GLM-5.2")
        void testReasoningEffortKeptFromGlm52() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().reasoningEffort("max").build();

            formatter.applyOptions(request, options, null);

            assertEquals("max", request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should reject disabling thinking on GLM-5.3 and GLM-5.4")
        void testRequiredModelsRejectDisable() {
            for (String model : new String[] {"glm-5.3", "glm-5.4"}) {
                OpenAIRequest request =
                        OpenAIRequest.builder().model(model).messages(List.of()).build();
                GenerateOptions options =
                        GenerateOptions.builder()
                                .additionalBodyParam("thinking", Map.of("type", "disabled"))
                                .build();

                IllegalArgumentException error =
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> formatter.applyOptions(request, options, null));
                assertTrue(error.getMessage().contains("always thinks"), model);

                OpenAIRequest includeRequest =
                        OpenAIRequest.builder().model(model).messages(List.of()).build();
                IllegalArgumentException includeError =
                        assertThrows(
                                IllegalArgumentException.class,
                                () ->
                                        formatter.applyOptions(
                                                includeRequest,
                                                GenerateOptions.builder()
                                                        .includeThoughts(false)
                                                        .build(),
                                                null));
                assertTrue(includeError.getMessage().contains("always thinks"), model);
            }
        }

        @Test
        @DisplayName("Should allow enabled thinking on GLM-5.3")
        void testRequiredModelsAllowEnabledThinking() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.3").messages(List.of()).build();
            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("thinking", Map.of("type", "enabled"))
                            .reasoningEffort("high")
                            .build();

            formatter.applyOptions(request, options, null);

            assertEquals(Map.of("type", "enabled"), request.getExtraParams().get("thinking"));
            assertEquals("high", request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should translate includeThoughts into the thinking body parameter")
        void testIncludeThoughtsMappedToThinking() {
            OpenAIRequest enabled =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();
            formatter.applyOptions(
                    enabled, GenerateOptions.builder().includeThoughts(true).build(), null);
            assertEquals(Map.of("type", "enabled"), enabled.getExtraParams().get("thinking"));

            OpenAIRequest disabled =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();
            formatter.applyOptions(
                    disabled, GenerateOptions.builder().includeThoughts(false).build(), null);
            assertEquals(Map.of("type", "disabled"), disabled.getExtraParams().get("thinking"));
        }

        @Test
        @DisplayName("Should preserve extra thinking fields when translating includeThoughts")
        void testIncludeThoughtsMergesExistingThinking() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.7").messages(List.of()).build();
            GenerateOptions options =
                    GenerateOptions.builder()
                            .includeThoughts(false)
                            .additionalBodyParam("thinking", Map.of("keep", "all"))
                            .build();

            formatter.applyOptions(request, options, null);

            assertEquals(
                    Map.of("type", "disabled", "keep", "all"),
                    request.getExtraParams().get("thinking"));
        }

        @Test
        @DisplayName("Should strip includeThoughts-derived thinking on unsupported models")
        void testIncludeThoughtsStrippedOnUnsupportedModel() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-4.4").messages(List.of()).build();

            formatter.applyOptions(
                    request, GenerateOptions.builder().includeThoughts(true).build(), null);

            assertTrue(request.getExtraParams() == null || request.getExtraParams().isEmpty());
        }

        @Test
        @DisplayName("Should keep GLM max_tokens precedence after base formatter changes")
        void testMaxTokensPrecedencePreserved() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("glm-5.2").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder().maxTokens(1024).maxCompletionTokens(4096).build();

            formatter.applyOptions(request, options, null);

            assertEquals(1024, request.getMaxTokens());
            assertNull(request.getMaxCompletionTokens());
        }
    }

    @Nested
    @DisplayName("doFormat Integration Tests")
    class DoFormatTests {

        @Test
        @DisplayName("Should ensure user message in formatted output")
        void testFormatEnsuresUserMessage() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.SYSTEM)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("You are helpful")
                                                            .build()))
                                    .build());

            List<OpenAIMessage> result = formatter.format(messages);

            // Should have system message + placeholder user message
            assertEquals(2, result.size());
            assertEquals("system", result.get(0).getRole());
            assertEquals("user", result.get(1).getRole());
        }

        @Test
        @DisplayName("Should ensure user message on the options-aware format path")
        void testFormatWithOptionsEnsuresUserMessage() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.SYSTEM)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("You are helpful")
                                                            .build()))
                                    .build());

            List<OpenAIMessage> result =
                    formatter.format(messages, GenerateOptions.builder().build());

            assertEquals(2, result.size());
            assertEquals("system", result.get(0).getRole());
            assertEquals("user", result.get(1).getRole());
        }

        @Test
        @DisplayName("Should not add placeholder if user message exists")
        void testFormatWithExistingUserMessage() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.SYSTEM)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("You are helpful")
                                                            .build()))
                                    .build(),
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .content(List.of(TextBlock.builder().text("Hello").build()))
                                    .build());

            List<OpenAIMessage> result = formatter.format(messages);

            assertEquals(2, result.size());
            assertEquals("system", result.get(0).getRole());
            assertEquals("user", result.get(1).getRole());
            assertEquals("Hello", result.get(1).getContentAsString());
        }

        @Test
        @DisplayName("Should format assistant messages correctly")
        void testFormatAssistantMessages() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .content(List.of(TextBlock.builder().text("Hello").build()))
                                    .build(),
                            Msg.builder()
                                    .role(MsgRole.ASSISTANT)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("Hello! How can I help?")
                                                            .build()))
                                    .build());

            List<OpenAIMessage> result = formatter.format(messages);

            assertEquals(2, result.size());
            assertEquals("assistant", result.get(1).getRole());
            assertEquals("Hello! How can I help?", result.get(1).getContentAsString());
        }

        @Test
        @DisplayName("Should strip name from all GLM messages")
        void testFormatStripsMessageNames() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.SYSTEM)
                                    .name("System Agent")
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("You are helpful")
                                                            .build()))
                                    .build(),
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .name("Alice")
                                    .content(List.of(TextBlock.builder().text("Hello").build()))
                                    .build(),
                            Msg.builder()
                                    .role(MsgRole.ASSISTANT)
                                    .name("Bob")
                                    .content(List.of(TextBlock.builder().text("Hi").build()))
                                    .build());

            List<OpenAIMessage> result = formatter.format(messages);

            assertEquals(3, result.size());
            assertTrue(result.stream().allMatch(message -> message.getName() == null));
        }

        @Test
        @DisplayName("Should handle empty message list")
        void testFormatEmptyList() {
            List<OpenAIMessage> result = formatter.format(List.of());

            // Should add placeholder user message
            assertEquals(1, result.size());
            assertEquals("user", result.get(0).getRole());
        }
    }

    @Nested
    @DisplayName("applyToolChoice Integration Tests")
    class ApplyToolChoiceIntegrationTests {

        @Test
        @DisplayName("Should apply tool choice through formatter")
        void testApplyToolChoiceThroughFormatter() {
            OpenAIToolFunction function = new OpenAIToolFunction();
            function.setName("get_weather");
            OpenAITool tool = new OpenAITool();
            tool.setFunction(function);
            tool.setType("function");

            OpenAIRequest request =
                    OpenAIRequest.builder()
                            .model("glm-4.7")
                            .messages(List.of())
                            .tools(List.of(tool))
                            .build();

            formatter.applyToolChoice(request, new ToolChoice.Specific("get_weather"));

            // GLM should degrade unsupported forced choices to auto
            assertEquals("auto", request.getToolChoice());
        }

        @Test
        @DisplayName("Should remove tools through formatter for None")
        void testApplyToolChoiceNoneThroughFormatter() {
            OpenAIToolFunction function = new OpenAIToolFunction();
            function.setName("get_weather");
            OpenAITool tool = new OpenAITool();
            tool.setFunction(function);
            tool.setType("function");

            OpenAIRequest request =
                    OpenAIRequest.builder()
                            .model("glm-4.7")
                            .messages(List.of())
                            .tools(List.of(tool))
                            .build();

            formatter.applyToolChoice(request, new ToolChoice.None());

            assertNull(request.getTools());
            assertNull(request.getToolChoice());
        }
    }
}
