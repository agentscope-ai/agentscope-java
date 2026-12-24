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
package io.agentscope.extensions.model.dashscope.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.accumulator.ToolCallsAccumulator;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.dto.DashScopeChoice;
import io.agentscope.extensions.model.dashscope.dto.DashScopeFunction;
import io.agentscope.extensions.model.dashscope.dto.DashScopeMessage;
import io.agentscope.extensions.model.dashscope.dto.DashScopeOutput;
import io.agentscope.extensions.model.dashscope.dto.DashScopeResponse;
import io.agentscope.extensions.model.dashscope.dto.DashScopeToolCall;
import io.agentscope.extensions.model.dashscope.dto.DashScopeUsage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Tests for DashScopeResponseParser. */
@Tag("unit")
class DashScopeResponseParserTest {

    private DashScopeResponseParser parser;
    private Instant startTime;

    @BeforeEach
    void setUp() {
        parser = new DashScopeResponseParser();
        startTime = Instant.now();
    }

    @Test
    void testParseSimpleTextResponse() {
        DashScopeMessage message =
                DashScopeMessage.builder()
                        .role("assistant")
                        .content("Hello, how can I help you?")
                        .build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);
        choice.setFinishReason("stop");

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-123");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals("req-123", chatResponse.getId());
        assertEquals("stop", chatResponse.getFinishReason());
        assertEquals(1, chatResponse.getContent().size());
        assertTrue(chatResponse.getContent().get(0) instanceof TextBlock);
        assertEquals(
                "Hello, how can I help you?",
                ((TextBlock) chatResponse.getContent().get(0)).getText());
    }

    @Test
    void testParseResponseWithThinkingContent() {
        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").content("The answer is 42.").build();
        message.setReasoningContent("Let me think about this step by step...");

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);
        choice.setFinishReason("stop");

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-thinking");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals(2, chatResponse.getContent().size());

        // ThinkingBlock should come first
        assertTrue(chatResponse.getContent().get(0) instanceof ThinkingBlock);
        assertEquals(
                "Let me think about this step by step...",
                ((ThinkingBlock) chatResponse.getContent().get(0)).getThinking());

        // Then TextBlock
        assertTrue(chatResponse.getContent().get(1) instanceof TextBlock);
        assertEquals("The answer is 42.", ((TextBlock) chatResponse.getContent().get(1)).getText());
    }

    @Test
    void testParseResponseWithToolCalls() {
        DashScopeFunction function =
                DashScopeFunction.of("get_weather", "{\"location\":\"Beijing\"}");
        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .id("call_123")
                        .type("function")
                        .function(function)
                        .build();

        DashScopeMessage message =
                DashScopeMessage.builder()
                        .role("assistant")
                        .content("Let me check the weather.")
                        .toolCalls(List.of(toolCall))
                        .build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);
        choice.setFinishReason("tool_calls");

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-tool");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals("tool_calls", chatResponse.getFinishReason());
        assertEquals(2, chatResponse.getContent().size());

        // TextBlock first
        assertTrue(chatResponse.getContent().get(0) instanceof TextBlock);

        // Then ToolUseBlock
        assertTrue(chatResponse.getContent().get(1) instanceof ToolUseBlock);
        ToolUseBlock toolUse = (ToolUseBlock) chatResponse.getContent().get(1);
        assertEquals("call_123", toolUse.getId());
        assertEquals("get_weather", toolUse.getName());
        assertTrue(toolUse.getInput().isEmpty());
    }

    @Test
    void testParseResponseWithUsage() {
        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").content("Hello!").build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);
        choice.setFinishReason("stop");

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeUsage usage = new DashScopeUsage();
        usage.setInputTokens(10);
        usage.setOutputTokens(5);

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-usage");
        response.setOutput(output);
        response.setUsage(usage);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertNotNull(chatResponse.getUsage());
        assertEquals(10, chatResponse.getUsage().getInputTokens());
        assertEquals(5, chatResponse.getUsage().getOutputTokens());
    }

    @Test
    void testParseResponseWithDetailedUsage() {
        String json =
                """
                {
                  "request_id": "req-detailed-usage",
                  "output": {
                    "choices": [
                      {
                        "message": {
                          "role": "assistant",
                          "content": "Hello!"
                        },
                        "finish_reason": "stop"
                      }
                    ]
                  },
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 50,
                    "total_tokens": 150,
                    "output_tokens_details": {
                      "reasoning_tokens": 20
                    },
                    "prompt_tokens_details": {
                      "cached_tokens": 70,
                      "cache_creation_input_tokens": 8
                    }
                  }
                }
                """;
        DashScopeResponse response =
                JsonUtils.getJsonCodec().fromJson(json, DashScopeResponse.class);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertNotNull(chatResponse.getUsage());
        assertEquals(100, chatResponse.getUsage().getInputTokens());
        assertEquals(50, chatResponse.getUsage().getOutputTokens());
        assertEquals(70, chatResponse.getUsage().getCachedTokens());
        assertEquals(20, chatResponse.getUsage().getReasoningTokens());
        assertEquals(8, chatResponse.getUsage().getCacheCreationTokens());
        assertEquals(0, chatResponse.getUsage().getToolUsePromptTokens());
    }

    @Test
    void testParseEmptyResponse() {
        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-empty");

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals("req-empty", chatResponse.getId());
        assertTrue(chatResponse.getContent().isEmpty());
        assertNull(chatResponse.getUsage());
    }

    @Test
    void testParseResponseWithEmptyChoices() {
        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of());

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-empty-choices");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertTrue(chatResponse.getContent().isEmpty());
    }

    @Test
    void testParseResponseWithOutputLevelFinishReason() {
        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").content("Done").build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);
        // No finish_reason at choice level

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));
        output.setFinishReason("length");

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-output-finish");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals("length", chatResponse.getFinishReason());
    }

    @Test
    void testParseResponseWithInvalidToolCallJson() {
        DashScopeFunction function = DashScopeFunction.of("my_tool", "invalid-json");
        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .id("call_invalid")
                        .type("function")
                        .function(function)
                        .build();

        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(toolCall)).build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-invalid-json");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals(1, chatResponse.getContent().size());
        assertTrue(chatResponse.getContent().get(0) instanceof ToolUseBlock);
        ToolUseBlock toolUse = (ToolUseBlock) chatResponse.getContent().get(0);
        assertEquals("invalid-json", toolUse.getContent());
    }

    @Test
    void testParseResponseWithFragmentToolCall() {
        // Simulate streaming tool call with fragment (no name, only arguments)
        DashScopeFunction function = new DashScopeFunction();
        function.setArguments("{\"partial\":\"data\"}");

        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .id("fragment_1")
                        .type("function")
                        .function(function)
                        .build();

        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(toolCall)).build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-fragment");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals(1, chatResponse.getContent().size());
        assertTrue(chatResponse.getContent().get(0) instanceof ToolUseBlock);
        ToolUseBlock toolUse = (ToolUseBlock) chatResponse.getContent().get(0);
        assertEquals(DashScopeResponseParser.FRAGMENT_PLACEHOLDER, toolUse.getName());
    }

    @Test
    void testParseResponseWithNullToolCalls() {
        DashScopeMessage message =
                DashScopeMessage.builder()
                        .role("assistant")
                        .content("No tools here")
                        .toolCalls(null)
                        .build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-no-tools");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertEquals(1, chatResponse.getContent().size());
        assertTrue(chatResponse.getContent().get(0) instanceof TextBlock);
    }

    @Test
    void testParseResponseWithEmptyContent() {
        DashScopeMessage message = DashScopeMessage.builder().role("assistant").content("").build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-empty-content");
        response.setOutput(output);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertTrue(chatResponse.getContent().isEmpty());
    }

    @Test
    void testParseResponseWithNullUsageFields() {
        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").content("Test").build();

        DashScopeChoice choice = new DashScopeChoice();
        choice.setMessage(message);

        DashScopeOutput output = new DashScopeOutput();
        output.setChoices(List.of(choice));

        DashScopeUsage usage = new DashScopeUsage();
        // Leave inputTokens and outputTokens as null

        DashScopeResponse response = new DashScopeResponse();
        response.setRequestId("req-null-usage");
        response.setOutput(output);
        response.setUsage(usage);

        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertNotNull(chatResponse);
        assertNotNull(chatResponse.getUsage());
        assertEquals(0, chatResponse.getUsage().getInputTokens());
        assertEquals(0, chatResponse.getUsage().getOutputTokens());
    }

    @Test
    void testAddToolCallsFromMessageWithEmptyList() {
        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(List.of()).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(message, blocks);

        assertTrue(blocks.isEmpty());
    }

    @Test
    void testAddToolCallsFromMessageWithNullFunction() {
        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .id("call_null_func")
                        .type("function")
                        .function(null)
                        .build();

        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(toolCall)).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(message, blocks);

        assertTrue(blocks.isEmpty());
    }

    @Test
    void testAddToolCallsFromMessageWithNullToolCallInList() {
        List<DashScopeToolCall> toolCalls = new ArrayList<>();
        toolCalls.add(null);
        toolCalls.add(
                DashScopeToolCall.builder()
                        .id("valid_call")
                        .type("function")
                        .function(DashScopeFunction.of("valid_tool", "{}"))
                        .build());

        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(toolCalls).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(message, blocks);

        assertEquals(1, blocks.size());
        assertTrue(blocks.get(0) instanceof ToolUseBlock);
        assertEquals("valid_tool", ((ToolUseBlock) blocks.get(0)).getName());
    }

    @Test
    void testAddToolCallsWithAutoGeneratedId() {
        DashScopeFunction function = DashScopeFunction.of("test_tool", "{\"key\":\"value\"}");
        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .type("function")
                        .function(function)
                        .build(); // No id set

        DashScopeMessage message =
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(toolCall)).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(message, blocks);

        assertEquals(1, blocks.size());
        assertTrue(blocks.get(0) instanceof ToolUseBlock);
        ToolUseBlock toolUse = (ToolUseBlock) blocks.get(0);
        assertNotNull(toolUse.getId());
        assertTrue(toolUse.getId().startsWith("tool_call_"));
    }

    @Test
    void testFragmentChunkWithoutIdCarriesNoSynthesizedId() {
        // Continuation chunks carry neither a name nor an id (see addToolCallsFromMessage).
        DashScopeFunction fragmentFunction = new DashScopeFunction();
        fragmentFunction.setArguments("\"}");
        DashScopeToolCall fragment =
                DashScopeToolCall.builder().type("function").function(fragmentFunction).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(fragment)).build(),
                blocks);

        assertEquals(1, blocks.size());
        ToolUseBlock toolUse = (ToolUseBlock) blocks.get(0);
        assertEquals(DashScopeResponseParser.FRAGMENT_PLACEHOLDER, toolUse.getName());
        assertTrue(
                toolUse.getId() == null || toolUse.getId().isEmpty(),
                "Fragment must not carry a synthesized id, found: " + toolUse.getId());
    }

    @Test
    void testFragmentChunkWithoutIdMergesIntoParentToolCall() {
        // First chunk carries id and name, the continuation fragment carries neither -
        // both must accumulate into a single tool call.
        DashScopeToolCall firstChunk =
                DashScopeToolCall.builder()
                        .id("call_abc")
                        .type("function")
                        .function(DashScopeFunction.of("get_weather", "{\"city\":\"SF\""))
                        .build();
        DashScopeFunction fragmentFunction = new DashScopeFunction();
        fragmentFunction.setArguments("\"}");
        DashScopeToolCall fragment =
                DashScopeToolCall.builder().type("function").function(fragmentFunction).build();

        List<ContentBlock> blocks = new ArrayList<>();
        parser.addToolCallsFromMessage(
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(firstChunk)).build(),
                blocks);
        parser.addToolCallsFromMessage(
                DashScopeMessage.builder().role("assistant").toolCalls(List.of(fragment)).build(),
                blocks);

        ToolCallsAccumulator accumulator = new ToolCallsAccumulator();
        for (ContentBlock block : blocks) {
            accumulator.add((ToolUseBlock) block);
        }

        List<ToolUseBlock> toolCalls = accumulator.getAllAccumulatedToolCalls();
        assertEquals(1, toolCalls.size(), "Fragment must merge into its parent tool call");
        assertEquals("call_abc", toolCalls.get(0).getId());
        assertEquals("get_weather", toolCalls.get(0).getName());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testParseResponseExposesStructuredSearchInfo() throws Exception {
        String expectedSearchInfoJson =
                """
                {
                  "search_results": [
                    {
                      "index": 7,
                      "title": "A",
                      "url": "https://example.org/a",
                      "site_name": "Example",
                      "icon": ""
                    },
                    {
                      "index": 2,
                      "title": "B",
                      "url": "https://example.org/b"
                    }
                  ],
                  "extra_tool_info": [
                    {
                      "tool": "sample",
                      "result": "ok"
                    }
                  ],
                  "extension": null,
                  "unknown_field": {
                    "nested_null": null
                  }
                }
                """;
        String json =
                """
                {
                  "request_id": "r1",
                  "output": {
                    "choices": [
                      {
                        "message": {
                          "role": "assistant",
                          "content": "见[ref_7]"
                        },
                        "finish_reason": "stop"
                      }
                    ],
                    "search_info": %s
                  },
                  "usage": {
                    "input_tokens": 12,
                    "output_tokens": 6
                  }
                }
                """
                        .formatted(expectedSearchInfoJson);

        DashScopeResponse response =
                JsonUtils.getJsonCodec().fromJson(json, DashScopeResponse.class);
        ChatResponse chatResponse = parser.parseResponse(response, startTime);

        assertEquals("r1", chatResponse.getId());
        assertEquals("stop", chatResponse.getFinishReason());
        assertEquals(1, chatResponse.getContent().size());
        assertEquals("见[ref_7]", ((TextBlock) chatResponse.getContent().get(0)).getText());
        assertNotNull(chatResponse.getUsage());
        assertEquals(12, chatResponse.getUsage().getInputTokens());
        assertEquals(6, chatResponse.getUsage().getOutputTokens());

        assertNotNull(chatResponse.getMetadata(), "Expected dashscope.search_info metadata");
        assertTrue(
                chatResponse.getMetadata().containsKey("dashscope.search_info"),
                "Expected dashscope.search_info key in response metadata");

        Object rawSearchInfo = chatResponse.getMetadata().get("dashscope.search_info");
        assertTrue(rawSearchInfo instanceof Map<?, ?>);
        Map<String, Object> searchInfo = (Map<String, Object>) rawSearchInfo;
        assertTrue(searchInfo.containsKey("extension"));
        assertNull(searchInfo.get("extension"));

        List<Map<String, Object>> results =
                (List<Map<String, Object>>) searchInfo.get("search_results");
        assertEquals(2, results.size());
        assertEquals(7, results.get(0).get("index"));
        assertTrue(results.get(0).get("index") instanceof Integer);
        assertEquals(2, results.get(1).get("index"));
        assertTrue(results.get(1).get("index") instanceof Integer);

        ObjectMapper mapper = new ObjectMapper();
        JsonNode expectedTree = mapper.readTree(expectedSearchInfoJson);
        JsonNode actualTree = mapper.readTree(JsonUtils.getJsonCodec().toJson(rawSearchInfo));
        assertEquals(expectedTree, actualTree);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testParseResponseDistinguishesEmptySearchInfoObjects() {
        String emptyObjJson =
                """
                {
                  "request_id": "r-empty-obj",
                  "output": {
                    "choices": [{"message": {"role": "assistant", "content": "ok"}}],
                    "search_info": {}
                  }
                }
                """;
        ChatResponse emptyObjResp =
                parser.parseResponse(
                        JsonUtils.getJsonCodec().fromJson(emptyObjJson, DashScopeResponse.class),
                        startTime);
        assertNotNull(emptyObjResp.getMetadata());
        assertTrue(
                emptyObjResp.getMetadata().containsKey(DashScopeOutput.SEARCH_INFO_METADATA_KEY));
        assertEquals(
                Map.of(), emptyObjResp.getMetadata().get(DashScopeOutput.SEARCH_INFO_METADATA_KEY));

        String emptyResultsJson =
                """
                {
                  "request_id": "r-empty-results",
                  "output": {
                    "choices": [{"message": {"role": "assistant", "content": "ok"}}],
                    "search_info": {"search_results": []}
                  }
                }
                """;
        ChatResponse emptyResultsResp =
                parser.parseResponse(
                        JsonUtils.getJsonCodec()
                                .fromJson(emptyResultsJson, DashScopeResponse.class),
                        startTime);
        assertNotNull(emptyResultsResp.getMetadata());
        assertTrue(
                emptyResultsResp
                        .getMetadata()
                        .containsKey(DashScopeOutput.SEARCH_INFO_METADATA_KEY));
        Map<String, Object> searchInfo =
                (Map<String, Object>)
                        emptyResultsResp
                                .getMetadata()
                                .get(DashScopeOutput.SEARCH_INFO_METADATA_KEY);
        assertEquals(List.of(), searchInfo.get("search_results"));
    }

    @Test
    void testParseResponseOmitsMissingNullAndNonObjectSearchInfo() {
        List<String> payloads =
                List.of(
                        "{\"request_id\":\"r-no-output\"}",
                        "{\"request_id\":\"r-missing\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}}",
                        "{\"request_id\":\"r-null\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"search_info\":null}}",
                        "{\"request_id\":\"r-array\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"search_info\":[]}}",
                        "{\"request_id\":\"r-string\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"search_info\":\"raw\"}}",
                        "{\"request_id\":\"r-number\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"search_info\":42}}",
                        "{\"request_id\":\"r-bool\",\"output\":{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"search_info\":true}}");

        for (String payload : payloads) {
            DashScopeResponse response =
                    JsonUtils.getJsonCodec().fromJson(payload, DashScopeResponse.class);
            ChatResponse chatResponse = parser.parseResponse(response, startTime);
            assertNull(chatResponse.getMetadata(), "Unexpected metadata for payload: " + payload);
            if (!"r-no-output".equals(chatResponse.getId())) {
                assertEquals(1, chatResponse.getContent().size());
                assertEquals("ok", ((TextBlock) chatResponse.getContent().get(0)).getText());
            }
        }
    }

    static void assertSearchInfoDelegated(
            BiFunction<DashScopeResponse, Instant, ChatResponse> parseFn) {
        String validJson =
                "{\"request_id\":\"r-valid\",\"output\":{\"choices\":[{\"message\":"
                        + "{\"role\":\"assistant\",\"content\":\"见[ref_7]\"},\"finish_reason\":"
                        + "\"stop\"}],\"search_info\":{\"search_results\":[{\"index\":7,"
                        + "\"title\":\"A\",\"url\":\"https://example.org/a\"}],"
                        + "\"extension\":null}}}";
        ChatResponse valid =
                parseFn.apply(
                        JsonUtils.getJsonCodec().fromJson(validJson, DashScopeResponse.class),
                        Instant.now());
        assertNotNull(valid.getMetadata());
        assertTrue(valid.getMetadata().containsKey(DashScopeOutput.SEARCH_INFO_METADATA_KEY));
        assertEquals("见[ref_7]", ((TextBlock) valid.getContent().get(0)).getText());

        String malformedJson =
                "{\"request_id\":\"r-bad\",\"output\":{\"choices\":[{\"message\":"
                        + "{\"role\":\"assistant\",\"content\":\"ok\"}}],"
                        + "\"search_info\":[\"not-an-object\"]}}";
        ChatResponse malformed =
                parseFn.apply(
                        JsonUtils.getJsonCodec().fromJson(malformedJson, DashScopeResponse.class),
                        Instant.now());
        assertNull(malformed.getMetadata());
        assertEquals("ok", ((TextBlock) malformed.getContent().get(0)).getText());
    }
}
