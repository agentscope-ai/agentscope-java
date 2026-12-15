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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.extensions.model.openai.dto.OpenAIChoice;
import io.agentscope.extensions.model.openai.dto.OpenAIFunction;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAIToolCall;
import io.agentscope.extensions.model.openai.dto.OpenAIUsage;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("unit")
class OpenAIRefusalParserTest {

    private final OpenAIResponseParser parser = new OpenAIResponseParser();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesRefusalOnlyResponse(boolean streaming) {
        ChatResponse result =
                parse(OpenAIMessage.builder().refusal("I cannot help.").build(), streaming);

        assertEquals(1, result.getContent().size());
        assertEquals(
                "I cannot help.",
                assertInstanceOf(TextBlock.class, result.getContent().get(0)).getText());
        assertEquals(Boolean.TRUE, result.getMetadata().get("openai.refusal"));
        assertEquals("response-id", result.getId());
        assertEquals("stop", result.getFinishReason());
        assertEquals(12, result.getUsage().getInputTokens());
        assertEquals(3, result.getUsage().getOutputTokens());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesOtherBlocksAlongsideRefusal(boolean streaming) {
        OpenAIMessage message =
                OpenAIMessage.builder()
                        .reasoningContent("Thinking")
                        .content("Ordinary text")
                        .refusal("Refusal text")
                        .toolCalls(
                                List.of(
                                        OpenAIToolCall.builder()
                                                .id("call-1")
                                                .index(0)
                                                .type("function")
                                                .function(OpenAIFunction.of("lookup", "{}"))
                                                .build()))
                        .build();

        ChatResponse result = parse(message, streaming);

        assertEquals(4, result.getContent().size());
        assertEquals(
                "Thinking",
                assertInstanceOf(ThinkingBlock.class, result.getContent().get(0)).getThinking());
        assertEquals(
                "Ordinary text",
                assertInstanceOf(TextBlock.class, result.getContent().get(1)).getText());
        assertEquals(
                "Refusal text",
                assertInstanceOf(TextBlock.class, result.getContent().get(2)).getText());
        assertEquals(
                "lookup",
                assertInstanceOf(ToolUseBlock.class, result.getContent().get(3)).getName());
        assertEquals(Boolean.TRUE, result.getMetadata().get("openai.refusal"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ignoresAbsentOrEmptyRefusal(boolean streaming) {
        for (String refusal : new String[] {null, ""}) {
            ChatResponse result =
                    parse(
                            OpenAIMessage.builder().content("Normal").refusal(refusal).build(),
                            streaming);
            assertEquals(1, result.getContent().size());
            assertEquals(
                    "Normal",
                    assertInstanceOf(TextBlock.class, result.getContent().get(0)).getText());
            assertFalse(
                    result.getMetadata() != null
                            && result.getMetadata().containsKey("openai.refusal"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesWhitespaceRefusal(boolean streaming) {
        ChatResponse result = parse(OpenAIMessage.builder().refusal(" ").build(), streaming);
        assertEquals(1, result.getContent().size());
        assertEquals(" ", assertInstanceOf(TextBlock.class, result.getContent().get(0)).getText());
        assertEquals(Boolean.TRUE, result.getMetadata().get("openai.refusal"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void doesNotLeakRefusalMarkerAcrossResponses(boolean streaming) {
        parse(OpenAIMessage.builder().refusal("Refused").build(), streaming);
        ChatResponse normal = parse(OpenAIMessage.builder().content("Normal").build(), streaming);
        assertFalse(
                normal.getMetadata() != null && normal.getMetadata().containsKey("openai.refusal"));
    }

    private ChatResponse parse(OpenAIMessage message, boolean streaming) {
        OpenAIChoice choice = new OpenAIChoice();
        choice.setIndex(0);
        choice.setFinishReason("stop");
        if (streaming) {
            choice.setDelta(message);
        } else {
            choice.setMessage(message);
        }
        OpenAIUsage usage = new OpenAIUsage();
        usage.setPromptTokens(12);
        usage.setCompletionTokens(3);
        OpenAIResponse response = new OpenAIResponse();
        response.setId("response-id");
        response.setObject(streaming ? "chat.completion.chunk" : "chat.completion");
        response.setChoices(List.of(choice));
        response.setUsage(usage);
        return parser.parseResponse(response, Instant.now());
    }
}
