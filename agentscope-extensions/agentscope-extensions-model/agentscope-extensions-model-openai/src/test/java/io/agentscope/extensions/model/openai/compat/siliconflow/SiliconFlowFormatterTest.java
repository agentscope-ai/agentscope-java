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
package io.agentscope.extensions.model.openai.compat.siliconflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
@DisplayName("SiliconFlowFormatter Unit Tests")
class SiliconFlowFormatterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SiliconFlowFormatter formatter;

    @BeforeEach
    void setUp() {
        formatter = new SiliconFlowFormatter();
    }

    @Test
    void supportsStrictReturnsFalseAndOmitsStrictFromSerializedTool() throws Exception {
        assertFalse(formatter.supportsStrict());

        OpenAIRequest request =
                OpenAIRequest.builder()
                        .model("deepseek-ai/DeepSeek-V4-Flash")
                        .messages(List.of())
                        .build();
        ToolSchema tool =
                ToolSchema.builder()
                        .name("get_weather")
                        .description("Get weather for a city")
                        .strict(true)
                        .parameters(
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("city", Map.of("type", "string")),
                                        "required", List.of("city")))
                        .build();

        formatter.applyTools(request, List.of(tool));

        assertNotNull(request.getTools());
        assertEquals(1, request.getTools().size());
        assertNull(request.getTools().get(0).getFunction().getStrict());

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(request));
        JsonNode functionNode = json.get("tools").get(0).get("function");
        assertFalse(functionNode.has("strict"));
    }

    @Test
    void joinsMultipleThinkingBlocksAndPreservesToolCalls() {
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("A").build(),
                                        ThinkingBlock.builder().thinking("B").build(),
                                        ToolUseBlock.builder()
                                                .id("call_1")
                                                .name("get_weather")
                                                .input(Map.of("city", "Beijing"))
                                                .content("{\"city\":\"Beijing\"}")
                                                .build()))
                        .build();

        List<OpenAIMessage> messages = formatter.format(List.of(assistant));

        assertEquals(1, messages.size());
        assertEquals("A\nB", messages.get(0).getReasoningContent());
        assertNotNull(messages.get(0).getToolCalls());
        assertEquals(1, messages.get(0).getToolCalls().size());
        assertEquals("call_1", messages.get(0).getToolCalls().get(0).getId());
    }

    @Test
    void skipsEmptyThinkingBlocksWhenJoining() {
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("").build(),
                                        ThinkingBlock.builder().thinking("A").build(),
                                        ThinkingBlock.builder().thinking("").build(),
                                        ThinkingBlock.builder().thinking("B").build(),
                                        TextBlock.builder().text("Done").build()))
                        .build();

        List<OpenAIMessage> messages = formatter.format(List.of(assistant));

        assertEquals(1, messages.size());
        assertEquals("A\nB", messages.get(0).getReasoningContent());
    }

    @Test
    void singleThinkingBlockReplayedVerbatim() {
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("Step 1").build(),
                                        TextBlock.builder().text("Answer").build()))
                        .build();

        List<OpenAIMessage> messages = formatter.format(List.of(assistant));

        assertEquals(1, messages.size());
        assertEquals("Step 1", messages.get(0).getReasoningContent());
    }

    @Test
    void emptyThinkingBlockOmitsReasoningContent() {
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("").build(),
                                        TextBlock.builder().text("Answer").build()))
                        .build();

        List<OpenAIMessage> messages = formatter.format(List.of(assistant));

        assertEquals(1, messages.size());
        assertNull(messages.get(0).getReasoningContent());
    }

    @Test
    void absentThinkingBlockOmitsReasoningContent() {
        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(List.of(TextBlock.builder().text("Answer").build()))
                        .build();

        List<OpenAIMessage> messages = formatter.format(List.of(assistant));

        assertEquals(1, messages.size());
        assertNull(messages.get(0).getReasoningContent());
    }

    @Test
    void mapsMaxCompletionTokensToMaxTokensWhenMaxTokensUnset() {
        OpenAIRequest request = OpenAIRequest.builder().model("Qwen/Qwen3-32B").build();
        GenerateOptions options = GenerateOptions.builder().maxCompletionTokens(1024).build();

        formatter.applyOptions(request, options, null);

        assertEquals(1024, request.getMaxTokens());
        assertNull(request.getMaxCompletionTokens());
    }

    @Test
    void preservesMaxTokensWhenOnlyMaxTokensSet() {
        OpenAIRequest request = OpenAIRequest.builder().model("Qwen/Qwen3-32B").build();
        GenerateOptions options = GenerateOptions.builder().maxTokens(512).build();

        formatter.applyOptions(request, options, null);

        assertEquals(512, request.getMaxTokens());
        assertNull(request.getMaxCompletionTokens());
    }

    @Test
    void preservesMaxTokensAndClearsMaxCompletionTokensWhenBothSet() {
        OpenAIRequest request = OpenAIRequest.builder().model("Qwen/Qwen3-32B").build();
        GenerateOptions options =
                GenerateOptions.builder().maxTokens(512).maxCompletionTokens(1024).build();

        formatter.applyOptions(request, options, null);

        assertEquals(512, request.getMaxTokens());
        assertNull(request.getMaxCompletionTokens());
    }

    @Test
    void passesThroughThinkingBudgetAndReasoningEffort() {
        OpenAIRequest request =
                OpenAIRequest.builder().model("deepseek-ai/DeepSeek-V4-Flash").build();
        GenerateOptions options =
                GenerateOptions.builder().thinkingBudget(2048).reasoningEffort("high").build();

        formatter.applyOptions(request, options, null);

        assertEquals(2048, request.getThinkingBudget());
        assertEquals("high", request.getReasoningEffort());
    }
}
