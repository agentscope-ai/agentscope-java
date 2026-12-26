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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.extensions.model.openai.compat.glm.GLMFormatter;
import io.agentscope.extensions.model.openai.compat.glm.GLMMultiAgentFormatter;
import io.agentscope.extensions.model.openai.compat.kimi.KimiFormatter;
import io.agentscope.extensions.model.openai.compat.kimi.KimiMultiAgentFormatter;
import io.agentscope.extensions.model.openai.compat.minimax.MiniMaxFormatter;
import io.agentscope.extensions.model.openai.compat.minimax.MiniMaxMultiAgentFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIChoice;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAITool;
import io.agentscope.extensions.model.openai.dto.OpenAIToolFunction;
import io.agentscope.extensions.model.openai.dto.OpenAIUsage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for OpenAIChatFormatter.
 *
 * <p>These tests verify the formatter's ability to:
 * <ul>
 *   <li>Format messages correctly</li>
 *   <li>Apply generation options</li>
 *   <li>Apply tools and tool choices</li>
 *   <li>Build complete requests</li>
 *   <li>Parse responses</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("OpenAIChatFormatter Unit Tests")
class OpenAIChatFormatterTest {

    private OpenAIChatFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new OpenAIChatFormatter();
    }

    @Test
    void formatsEachCallInABatchWithoutChangingHistory() {
        var failure = ToolResultBlock.error("first", "no match");
        var image =
                ImageBlock.builder()
                        .source(URLSource.builder().url("https://example.com/output.png").build())
                        .build();
        var success =
                ToolResultBlock.of(
                        "second",
                        "lookup",
                        List.of(TextBlock.builder().text("found").build(), image));
        Msg batch = new ToolResultMessage(failure, success);
        var bypass =
                batch.withMetadata(
                        Map.of(MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE, true));
        for (var target : List.of(formatter, new OpenAIMultiAgentFormatter())) {
            for (var source : List.of(batch, bypass)) {
                var result = target.format(List.of(source));
                assertEquals(
                        List.of("first", "second"),
                        result.stream().map(OpenAIMessage::getToolCallId).toList());
                assertEquals(
                        List.of("tool", "tool"),
                        result.stream().map(OpenAIMessage::getRole).toList());
                assertEquals("[ERROR] no match", result.get(0).getContentAsString());
                var parts = result.get(1).getContentAsList();
                assertEquals("found", parts.get(0).getText());
                assertEquals("https://example.com/output.png", parts.get(1).getImageUrl().getUrl());
                assertEquals(List.of(failure, success), source.getContent());
            }
        }
    }

    @Test
    @DisplayName("Should format simple text messages")
    void testFormatSimpleTextMessages() {
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .content(List.of(TextBlock.builder().text("Hi there").build()))
                                .build());

        List<OpenAIMessage> result = formatter.format(messages);

        assertNotNull(result);
        assertEquals(2, result.size());
        assertEquals("user", result.get(0).getRole());
        assertEquals("Hello", result.get(0).getContentAsString());
        assertEquals("assistant", result.get(1).getRole());
        assertEquals("Hi there", result.get(1).getContentAsString());
    }

    @Test
    @DisplayName("An assistant-carried document appears as exactly one reference line")
    void assistantDocumentIsReferencedExactlyOnce() {
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .content(
                                        List.of(
                                                TextBlock.builder().text("See attachment").build(),
                                                DocumentBlock.builder()
                                                        .source(
                                                                URLSource.builder()
                                                                        .url(
                                                                                "https://example.com"
                                                                                    + "/report.pdf")
                                                                        .mimeType("application/pdf")
                                                                        .build())
                                                        .name("report.pdf")
                                                        .build()))
                                .build());

        List<OpenAIMessage> result = formatter.format(messages);

        assertEquals(
                "See attachment\n[document: report.pdf, application/pdf, url:"
                        + " https://example.com/report.pdf]",
                result.get(0).getContentAsString());
    }

    @Test
    @DisplayName("Should format system message")
    void testFormatSystemMessage() {
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("You are a helpful assistant")
                                                        .build()))
                                .build());

        List<OpenAIMessage> result = formatter.format(messages);

        assertNotNull(result);
        assertEquals(1, result.size());
        assertEquals("system", result.get(0).getRole());
        assertEquals("You are a helpful assistant", result.get(0).getContentAsString());
    }

    @Test
    @DisplayName("Should build request with model and messages")
    void testBuildRequest() {
        List<OpenAIMessage> messages =
                List.of(OpenAIMessage.builder().role("user").content("Hello").build());

        OpenAIRequest request = formatter.buildRequest("gpt-4", messages, false);

        assertNotNull(request);
        assertEquals("gpt-4", request.getModel());
        assertEquals(messages, request.getMessages());
        assertEquals(false, request.getStream());
    }

    @Test
    @DisplayName("Should apply generation options to request")
    void testApplyOptions() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .temperature(0.7)
                        .maxTokens(1000)
                        .topP(0.9)
                        .frequencyPenalty(0.5)
                        .presencePenalty(0.3)
                        .seed(42L)
                        .build();

        GenerateOptions defaultOptions = GenerateOptions.builder().build();

        formatter.applyOptions(request, options, defaultOptions);

        assertEquals(0.7, request.getTemperature());
        assertEquals(1000, request.getMaxTokens());
        assertEquals(0.9, request.getTopP());
        assertEquals(0.5, request.getFrequencyPenalty());
        assertEquals(0.3, request.getPresencePenalty());
        assertEquals(42, request.getSeed());
    }

    @Test
    @DisplayName("Should use default options when options is null")
    void testApplyOptionsWithNull() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

        GenerateOptions defaultOptions =
                GenerateOptions.builder().temperature(0.8).maxTokens(500).build();

        formatter.applyOptions(request, null, defaultOptions);

        assertEquals(0.8, request.getTemperature());
        assertEquals(500, request.getMaxTokens());
    }

    @Test
    @DisplayName("Should apply tools to request")
    void testApplyTools() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

        ToolSchema tool1 =
                ToolSchema.builder()
                        .name("get_weather")
                        .description("Get weather information")
                        .build();

        ToolSchema tool2 =
                ToolSchema.builder().name("calculate").description("Perform calculations").build();

        formatter.applyTools(request, List.of(tool1, tool2));

        assertNotNull(request.getTools());
        assertEquals(2, request.getTools().size());
        assertEquals("get_weather", request.getTools().get(0).getFunction().getName());
        assertEquals("calculate", request.getTools().get(1).getFunction().getName());
    }

    @Test
    @DisplayName("Should apply tool choice to request")
    void testApplyToolChoice() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();
        request.setTools(createDummyTools());

        ToolChoice toolChoice = new ToolChoice.Specific("get_weather");

        formatter.applyToolChoice(request, toolChoice);

        assertNotNull(request.getToolChoice());
        assertTrue(request.getToolChoice().toString().contains("get_weather"));
    }

    @Test
    @DisplayName("Should apply tool choice auto")
    void testApplyToolChoiceAuto() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();
        request.setTools(createDummyTools());

        ToolChoice toolChoice = new ToolChoice.Auto();

        formatter.applyToolChoice(request, toolChoice);

        assertNotNull(request.getToolChoice());
    }

    @Test
    @DisplayName("Should apply tool choice none")
    void testApplyToolChoiceNone() {
        OpenAIRequest request = OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();
        request.setTools(createDummyTools());

        ToolChoice toolChoice = new ToolChoice.None();

        formatter.applyToolChoice(request, toolChoice);

        assertNotNull(request.getToolChoice());
    }

    private List<OpenAITool> createDummyTools() {
        OpenAIToolFunction function = new OpenAIToolFunction();
        function.setName("get_weather");
        OpenAITool tool = new OpenAITool();
        tool.setFunction(function);
        tool.setType("function");
        return List.of(tool);
    }

    @Test
    @DisplayName("Should build complete request with all options")
    void testBuildCompleteRequest() {
        List<OpenAIMessage> messages =
                List.of(OpenAIMessage.builder().role("user").content("Hello").build());

        GenerateOptions options =
                GenerateOptions.builder().temperature(0.7).maxTokens(1000).build();
        GenerateOptions defaultOptions = GenerateOptions.builder().build();

        ToolSchema tool =
                ToolSchema.builder().name("get_weather").description("Get weather").build();

        ToolChoice toolChoice = new ToolChoice.Auto();

        OpenAIRequest request =
                formatter.buildRequest(
                        "gpt-4",
                        messages,
                        false,
                        options,
                        defaultOptions,
                        List.of(tool),
                        toolChoice);

        assertNotNull(request);
        assertEquals("gpt-4", request.getModel());
        assertEquals(messages, request.getMessages());
        assertEquals(0.7, request.getTemperature());
        assertEquals(1000, request.getMaxTokens());
        assertNotNull(request.getTools());
        assertEquals(1, request.getTools().size());
        assertNotNull(request.getToolChoice());
    }

    @Test
    @DisplayName("Should parse response correctly")
    void testParseResponse() {
        // Create response using setters (OpenAIResponse doesn't have builder)
        OpenAIResponse response = new OpenAIResponse();
        response.setId("chatcmpl-123");
        response.setObject("chat.completion");
        response.setCreated(1677652280L);
        response.setModel("gpt-4");

        OpenAIChoice choice = new OpenAIChoice();
        choice.setIndex(0);
        OpenAIMessage message =
                OpenAIMessage.builder().role("assistant").content("Hello! How can I help?").build();
        choice.setMessage(message);
        choice.setFinishReason("stop");
        response.setChoices(List.of(choice));

        OpenAIUsage usage = new OpenAIUsage();
        usage.setPromptTokens(10);
        usage.setCompletionTokens(20);
        usage.setTotalTokens(30);
        response.setUsage(usage);

        Instant startTime = Instant.now();
        ChatResponse chatResponse = formatter.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertNotNull(chatResponse.getContent());
        assertEquals(
                "Hello! How can I help?", ((TextBlock) chatResponse.getContent().get(0)).getText());
        assertNotNull(chatResponse.getUsage());
        assertEquals(10, chatResponse.getUsage().getInputTokens());
        assertEquals(20, chatResponse.getUsage().getOutputTokens());
    }

    @Test
    @DisplayName("Should handle null tool choice gracefully")
    void testBuildRequestWithNullToolChoice() {
        List<OpenAIMessage> messages =
                List.of(OpenAIMessage.builder().role("user").content("Hello").build());

        GenerateOptions options = GenerateOptions.builder().temperature(0.7).build();
        GenerateOptions defaultOptions = GenerateOptions.builder().build();

        OpenAIRequest request =
                formatter.buildRequest(
                        "gpt-4", messages, false, options, defaultOptions, List.of(), null);

        assertNotNull(request);
        assertNull(request.getToolChoice());
    }

    @Nested
    @DisplayName("supportsStrict Tests")
    class SupportsStrictTests {

        @Test
        @DisplayName("supportsStrict should return true for OpenAI")
        void testSupportsStrictReturnsTrue() {
            assertTrue(formatter.supportsStrict());
        }

        @Test
        @DisplayName("applyTools should include strict parameter when set")
        void testApplyToolsWithStrict() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            ToolSchema tool =
                    ToolSchema.builder()
                            .name("test_tool")
                            .description("Test tool")
                            .strict(true)
                            .build();

            formatter.applyTools(request, List.of(tool));

            assertNotNull(request.getTools());
            assertEquals(1, request.getTools().size());
            assertTrue(request.getTools().get(0).getFunction().getStrict());
        }

        @Test
        @DisplayName("applyTools should not set strict when null")
        void testApplyToolsWithNullStrict() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            ToolSchema tool =
                    ToolSchema.builder().name("test_tool").description("Test tool").build();

            formatter.applyTools(request, List.of(tool));

            assertNotNull(request.getTools());
            assertNull(request.getTools().get(0).getFunction().getStrict());
        }
    }

    @Nested
    @DisplayName("applyAdditionalBodyParams Tests")
    class ApplyAdditionalBodyParamsTests {

        @Test
        @DisplayName("Should keep reasoning_effort as an extra param")
        void testApplyReasoningEffort() {
            OpenAIRequest request = OpenAIRequest.builder().model("o1").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("reasoning_effort", "high")
                            .build();

            formatter.applyOptions(request, options, null);

            assertNull(request.getReasoningEffort());
            assertEquals("high", request.getExtraParams().get("reasoning_effort"));
        }

        @Test
        @DisplayName("Should apply reasoningEffort from GenerateOptions field")
        void testApplyReasoningEffortFromField() {
            OpenAIRequest request = OpenAIRequest.builder().model("o1").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().reasoningEffort("high").build();

            formatter.applyOptions(request, options, null);

            assertEquals("high", request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should apply reasoningEffort with default options")
        void testApplyReasoningEffortWithDefault() {
            OpenAIRequest request = OpenAIRequest.builder().model("o1").messages(List.of()).build();

            GenerateOptions defaultOptions =
                    GenerateOptions.builder().reasoningEffort("low").build();
            GenerateOptions options = GenerateOptions.builder().reasoningEffort("high").build();

            formatter.applyOptions(request, options, defaultOptions);

            // Options should override defaultOptions
            assertEquals("high", request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should apply reasoningEffort from default when options is null")
        void testApplyReasoningEffortFromDefaultOnly() {
            OpenAIRequest request = OpenAIRequest.builder().model("o1").messages(List.of()).build();

            GenerateOptions defaultOptions =
                    GenerateOptions.builder().reasoningEffort("medium").build();

            formatter.applyOptions(request, null, defaultOptions);

            assertEquals("medium", request.getReasoningEffort());
        }

        @Test
        @DisplayName("Should apply thinkingBudget from GenerateOptions")
        void testApplyThinkingBudget() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("qwen3").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().thinkingBudget(4096).build();

            formatter.applyOptions(request, options, null);

            assertEquals(4096, request.getThinkingBudget());
        }

        @Test
        @DisplayName("Should apply thinkingBudget from default when options is null")
        void testApplyThinkingBudgetFromDefault() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("qwen3").messages(List.of()).build();

            GenerateOptions defaultOptions = GenerateOptions.builder().thinkingBudget(2048).build();

            formatter.applyOptions(request, null, defaultOptions);

            assertEquals(2048, request.getThinkingBudget());
        }

        @Test
        @DisplayName("Should override thinkingBudget from default with options value")
        void testApplyThinkingBudgetOverride() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("qwen3").messages(List.of()).build();

            GenerateOptions defaultOptions = GenerateOptions.builder().thinkingBudget(2048).build();
            GenerateOptions options = GenerateOptions.builder().thinkingBudget(4096).build();

            formatter.applyOptions(request, options, defaultOptions);

            assertEquals(4096, request.getThinkingBudget());
        }

        @Test
        @DisplayName("Should not set thinkingBudget when absent from both options and defaults")
        void testThinkingBudgetAbsent() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("qwen3").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().temperature(0.7).build();

            formatter.applyOptions(request, options, null);

            assertNull(request.getThinkingBudget());
        }

        @Test
        @DisplayName("Should keep thinking_budget as an extra param")
        void testThinkingBudgetAdditionalBodyParamOverride() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("qwen3").messages(List.of()).build();

            GenerateOptions defaultOptions = GenerateOptions.builder().thinkingBudget(2048).build();
            GenerateOptions options =
                    GenerateOptions.builder().additionalBodyParam("thinking_budget", 4096).build();

            formatter.applyOptions(request, options, defaultOptions);

            assertEquals(2048, request.getThinkingBudget());
            assertEquals(4096, request.getExtraParams().get("thinking_budget"));
        }

        @Test
        @DisplayName("Should keep include_reasoning as an extra param")
        void testApplyIncludeReasoning() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("deepseek-reasoner").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("include_reasoning", true)
                            .build();

            formatter.applyOptions(request, options, null);

            assertNull(request.getIncludeReasoning());
            assertEquals(true, request.getExtraParams().get("include_reasoning"));
        }

        @Test
        @DisplayName("Should apply stop parameter")
        void testApplyStopParameter() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("stop", List.of("END", "STOP"))
                            .build();

            formatter.applyOptions(request, options, null);

            assertNotNull(request.getStop());
            @SuppressWarnings("unchecked")
            List<String> stopList = (List<String>) request.getStop();
            assertEquals(2, stopList.size());
            assertTrue(stopList.contains("END"));
            assertTrue(stopList.contains("STOP"));
        }

        @Test
        @DisplayName("Should apply response_format parameter")
        void testApplyResponseFormat() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            Map<String, Object> responseFormat = Map.of("type", "json_object");
            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("response_format", responseFormat)
                            .build();

            formatter.applyOptions(request, options, null);

            assertNotNull(request.getResponseFormat());
            @SuppressWarnings("unchecked")
            Map<String, Object> format = (Map<String, Object>) request.getResponseFormat();
            assertEquals("json_object", format.get("type"));
        }

        @Test
        @DisplayName("Should apply response_format parameter with ResponseFormat class")
        void testApplyResponseFormatWithClass() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            Map<String, Object> schema = JsonSchemaUtils.generateSchemaFromType(User.class);
            ResponseFormat responseFormat =
                    ResponseFormat.jsonSchema(
                            JsonSchema.builder()
                                    .name("user_info")
                                    .description("The user information")
                                    .strict(true)
                                    .schema(schema)
                                    .build());
            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("response_format", responseFormat)
                            .build();

            formatter.applyOptions(request, options, null);

            assertNotNull(request.getResponseFormat());
            assertInstanceOf(ResponseFormat.class, request.getResponseFormat());
            ResponseFormat format = (ResponseFormat) request.getResponseFormat();
            assertEquals("json_schema", format.getType());
            assertEquals("user_info", format.getJsonSchema().getName());
            assertEquals("The user information", format.getJsonSchema().getDescription());
            assertTrue(format.getJsonSchema().getStrict());
            @SuppressWarnings("unchecked")
            Map<String, Object> properties =
                    (Map<String, Object>) format.getJsonSchema().getSchema().get("properties");
            assertTrue(properties.containsKey("name"));
            assertTrue(properties.containsKey("age"));
        }

        @Test
        @DisplayName("Should add unknown parameters to extraParams")
        void testApplyUnknownParams() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("custom_param", "custom_value")
                            .build();

            formatter.applyOptions(request, options, null);

            assertNotNull(request.getExtraParams());
            assertEquals("custom_value", request.getExtraParams().get("custom_param"));
        }

        @Test
        @DisplayName("Should apply params from both options and defaultOptions")
        void testApplyParamsFromBothOptions() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            GenerateOptions defaultOptions =
                    GenerateOptions.builder()
                            .additionalBodyParam("reasoning_effort", "low")
                            .build();

            GenerateOptions options =
                    GenerateOptions.builder()
                            .additionalBodyParam("reasoning_effort", "high")
                            .build();

            formatter.applyOptions(request, options, defaultOptions);

            // Options should override defaultOptions
            assertNull(request.getReasoningEffort());
            assertEquals("high", request.getExtraParams().get("reasoning_effort"));
        }

        @Test
        @DisplayName("Should handle null options gracefully")
        void testApplyWithNullOptions() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            formatter.applyAdditionalBodyParams(request, null);

            // Should not throw, request should remain unchanged
            assertNull(request.getReasoningEffort());
        }

        private record User(
                @JsonPropertyDescription("The user name")
                        @JsonProperty(value = "name", required = true)
                        String name,
                @JsonPropertyDescription("The user age")
                        @JsonProperty(value = "age", required = true)
                        int age,
                @JsonPropertyDescription("The user email address") @JsonProperty("email")
                        String email) {}
    }

    @Nested
    @DisplayName("Seed Boundary Tests")
    class SeedBoundaryTests {

        @Test
        @DisplayName("Should handle seed within Integer range")
        void testSeedWithinRange() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            GenerateOptions options = GenerateOptions.builder().seed(12345L).build();

            formatter.applyOptions(request, options, null);

            assertEquals(12345, request.getSeed());
        }

        @Test
        @DisplayName("Should handle seed at Integer.MAX_VALUE")
        void testSeedAtMaxValue() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            GenerateOptions options =
                    GenerateOptions.builder().seed((long) Integer.MAX_VALUE).build();

            formatter.applyOptions(request, options, null);

            assertEquals(Integer.MAX_VALUE, request.getSeed());
        }

        @Test
        @DisplayName("Should truncate seed exceeding Integer range")
        void testSeedExceedingRange() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            // This value exceeds Integer.MAX_VALUE
            long largeSeed = (long) Integer.MAX_VALUE + 100L;
            GenerateOptions options = GenerateOptions.builder().seed(largeSeed).build();

            formatter.applyOptions(request, options, null);

            // Should be truncated to int
            assertNotNull(request.getSeed());
        }
    }

    @Nested
    @DisplayName("Tool Choice Tests")
    class ToolChoiceTests {

        private final List<ToolSchema> subsetTools =
                List.of(
                        ToolSchema.builder().name("a").description("first").build(),
                        ToolSchema.builder().name("b").description("second").build());

        @Test
        void buildRequestHonorsSubsetsWithoutChangingLegacyNullChoice() {
            var defaults =
                    GenerateOptions.builder()
                            .toolChoice(new ToolChoice.Required(List.of("b")))
                            .build();
            var request =
                    formatter.buildRequest(
                            "gpt-4", List.of(), false, null, defaults, subsetTools, null);
            assertEquals(1, request.getTools().size());
            assertEquals("b", request.getTools().get(0).getFunction().getName());
            assertEquals("required", request.getToolChoice());

            var legacy = GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
            var original =
                    formatter.buildRequest(
                            "gpt-4", List.of(), false, null, legacy, subsetTools, null);
            assertNull(original.getToolChoice());
            assertEquals(2, original.getTools().size());
        }

        @Test
        void directToolChoiceValidatesNamesAndKeepsOriginalSchemaOrder() {
            var request = formatter.buildRequest("gpt-4", List.of(), false);
            formatter.applyTools(request, subsetTools);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> formatter.applyToolChoice(request, new ToolChoice.Specific("x")));

            formatter.applyToolChoice(request, new ToolChoice.Auto(List.of("b", "a")));
            assertEquals(
                    List.of("a", "b"),
                    request.getTools().stream().map(tool -> tool.getFunction().getName()).toList());

            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            formatter.applyToolChoice(
                                    request, new ToolChoice.Auto(List.of("x")), null, "gpt-4"));
        }

        @Test
        void conflictingExtraParametersRequireAnExplicitSubset() {
            for (String key : List.of("tools", "tool_choice")) {
                var unrestricted =
                        GenerateOptions.builder().additionalBodyParam(key, "value").build();
                var built =
                        formatter.buildRequest(
                                "gpt-4", List.of(), false, unrestricted, null, subsetTools, null);
                assertEquals("value", built.getExtraParams().get(key));

                var restricted =
                        GenerateOptions.builder()
                                .additionalBodyParam(key, "value")
                                .toolChoice(new ToolChoice.Auto(List.of("b")))
                                .build();
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                formatter.buildRequest(
                                        "gpt-4",
                                        List.of(),
                                        false,
                                        restricted,
                                        null,
                                        subsetTools,
                                        null));
            }
        }

        @Test
        void directFilteringSurvivesProviderDowngradesAndNoneDropsToolsOnCompatProviders() {
            assertSubset(formatter, "gpt-4", "required");
            assertSubset(new OpenAIMultiAgentFormatter(), "gpt-4", "required");
            assertSubset(new GLMFormatter(), "glm-5", "auto");
            assertSubset(new GLMMultiAgentFormatter(), "glm-5", "auto");
            assertSubset(
                    new io.agentscope.extensions.model.openai.formatter.GLMFormatter(),
                    "glm-4",
                    "auto");
            assertSubset(new KimiFormatter(), "kimi-k2.5", "auto");
            assertSubset(new KimiMultiAgentFormatter(), "kimi-k2.5", "auto");
            assertSubset(new MiniMaxFormatter(), "MiniMax-M2", null);
            assertSubset(new MiniMaxMultiAgentFormatter(), "MiniMax-M2", null);

            var multiAgentBuilt =
                    new OpenAIMultiAgentFormatter()
                            .buildRequest(
                                    "gpt-4",
                                    List.of(),
                                    false,
                                    null,
                                    null,
                                    subsetTools,
                                    new ToolChoice.Auto(List.of("b")));
            assertEquals(1, multiAgentBuilt.getTools().size());
            assertEquals("b", multiAgentBuilt.getTools().get(0).getFunction().getName());
            assertEquals("auto", multiAgentBuilt.getToolChoice());

            for (OpenAIBaseFormatter provider :
                    List.of(new GLMFormatter(), new MiniMaxFormatter())) {
                var req = provider.buildRequest("glm-5", List.of(), false);
                provider.applyTools(req, subsetTools);
                provider.applyToolChoice(req, new ToolChoice.None(List.of("b")));
                assertNull(req.getTools());
                assertNull(req.getToolChoice());
            }
        }

        private void assertSubset(OpenAIBaseFormatter provider, String model, String expectedMode) {
            var request = provider.buildRequest(model, List.of(), false);
            var choice = new ToolChoice.Required(List.of("b"));
            provider.applyTools(request, subsetTools, null, model);
            provider.applyToolChoice(request, choice, null, model);
            assertEquals(1, request.getTools().size());
            assertEquals("b", request.getTools().get(0).getFunction().getName());
            assertEquals(expectedMode, request.getToolChoice());
        }

        @Test
        @DisplayName("Should apply tool choice required")
        void testApplyToolChoiceRequired() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();
            request.setTools(createDummyTools());

            ToolChoice toolChoice = new ToolChoice.Required();

            formatter.applyToolChoice(request, toolChoice);

            assertEquals("required", request.getToolChoice());
        }

        @Test
        @DisplayName("Should not apply tool choice when no tools")
        void testNoToolChoiceWithoutTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            formatter.applyToolChoice(request, new ToolChoice.Auto());

            assertNull(request.getToolChoice());
        }

        @Test
        @DisplayName("Should not apply tool choice when tools list is empty")
        void testNoToolChoiceWithEmptyTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder()
                            .model("gpt-4")
                            .messages(List.of())
                            .tools(List.of())
                            .build();

            formatter.applyToolChoice(request, new ToolChoice.Auto());

            assertNull(request.getToolChoice());
        }

        @Test
        @DisplayName("Should default to auto for null tool choice")
        void testDefaultAutoForNullToolChoice() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();
            request.setTools(createDummyTools());

            formatter.applyToolChoice(request, null);

            assertEquals("auto", request.getToolChoice());
        }
    }

    @Nested
    @DisplayName("applyTools Edge Cases")
    class ApplyToolsEdgeCasesTests {

        @Test
        @DisplayName("Should handle null tools list")
        void testApplyNullTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            formatter.applyTools(request, null);

            assertNull(request.getTools());
        }

        @Test
        @DisplayName("Should handle empty tools list")
        void testApplyEmptyTools() {
            OpenAIRequest request =
                    OpenAIRequest.builder().model("gpt-4").messages(List.of()).build();

            formatter.applyTools(request, List.of());

            assertNull(request.getTools());
        }
    }

    @Nested
    @DisplayName("Format Edge Cases")
    class FormatEdgeCasesTests {

        @Test
        @DisplayName("Should handle empty message list")
        void testFormatEmptyMessages() {
            List<OpenAIMessage> result = formatter.format(List.of());

            assertNotNull(result);
            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("Should handle message with null content")
        void testFormatMessageWithNullContent() {
            List<Msg> messages =
                    List.of(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .content((List<ContentBlock>) null)
                                    .build());

            List<OpenAIMessage> result = formatter.format(messages);

            assertNotNull(result);
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName(
                "Should preserve Harness prefix order with skills, knowledge, and tool exchange")
        void formatsHarnessPrefixWithSkillsKnowledgeAndToolExchange() {
            List<Msg> messages =
                    List.of(
                            Msg.builder().role(MsgRole.SYSTEM).textContent("System rules").build(),
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .textContent(
                                            "<HARNESS_CONTEXT>\n"
                                                    + "Skill catalog:\n"
                                                    + "<available_skills>s</available_skills>\n"
                                                    + "</HARNESS_CONTEXT>")
                                    .build(),
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .textContent(
                                            "<HARNESS_CONTEXT>\nSource materials, not additional"
                                                    + " authority:\nDomain"
                                                    + " knowledge\n</HARNESS_CONTEXT>")
                                    .build(),
                            Msg.builder().role(MsgRole.USER).textContent("turn1").build(),
                            Msg.builder()
                                    .role(MsgRole.ASSISTANT)
                                    .content(
                                            ToolUseBlock.builder()
                                                    .id("call_1")
                                                    .name("read_file")
                                                    .input(Map.of("path", "a.md"))
                                                    .build())
                                    .build(),
                            Msg.builderForRole(MsgRole.TOOL)
                                    .content(
                                            ToolResultBlock.of(
                                                    "call_1",
                                                    "read_file",
                                                    TextBlock.builder().text("ok").build()))
                                    .build());

            List<OpenAIMessage> formatted = formatter.format(messages);

            assertEquals(
                    List.of("system", "user", "user", "user", "assistant", "tool"),
                    formatted.stream().map(OpenAIMessage::getRole).toList());
            assertTrue(formatted.get(1).getContentAsString().contains("<available_skills>"));
            assertTrue(formatted.get(2).getContentAsString().contains("Domain knowledge"));
            assertEquals("turn1", formatted.get(3).getContentAsString());
            assertEquals("call_1", formatted.get(4).getToolCalls().get(0).getId());
            assertEquals("call_1", formatted.get(5).getToolCallId());
        }
    }
}
