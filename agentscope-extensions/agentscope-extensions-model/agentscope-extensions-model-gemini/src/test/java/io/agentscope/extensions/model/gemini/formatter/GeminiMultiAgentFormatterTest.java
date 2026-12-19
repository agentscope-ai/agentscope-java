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
package io.agentscope.extensions.model.gemini.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for GeminiMultiAgentFormatter.
 */
class GeminiMultiAgentFormatterTest {

    private final GeminiMultiAgentFormatter formatter = new GeminiMultiAgentFormatter();

    @Test
    void testFormatSystemMessage() {
        Msg systemMsg =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .content(List.of(TextBlock.builder().text("You are a helpful AI").build()))
                        .build();

        List<Content> contents = formatter.format(List.of(systemMsg));

        assertNotNull(contents);
        assertEquals(1, contents.size());

        // System message should be converted to user role for Gemini
        Content content = contents.get(0);
        assertEquals("user", content.role().get());
    }

    @Test
    void testFormatMultiAgentConversation() {
        Msg agent1 =
                Msg.builder()
                        .name("Agent1")
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Hello from Agent1").build()))
                        .build();

        Msg agent2 =
                Msg.builder()
                        .name("Agent2")
                        .role(MsgRole.ASSISTANT)
                        .content(List.of(TextBlock.builder().text("Hello from Agent2").build()))
                        .build();

        List<Content> contents = formatter.format(List.of(agent1, agent2));

        assertNotNull(contents);
        // Should merge into single content with history tags
        assertTrue(contents.size() >= 1);

        // Check that history tags are present in the text
        Content firstContent = contents.get(0);
        assertTrue(firstContent.parts().isPresent());
        String text = firstContent.parts().get().get(0).text().orElse("");
        assertTrue(text.contains("<history>"));
        assertTrue(text.contains("</history>"));
        assertTrue(text.contains("Agent1"));
        assertTrue(text.contains("Agent2"));
    }

    @Test
    void testFormatEmptyMessages() {
        List<Content> contents = formatter.format(List.of());

        assertNotNull(contents);
        assertEquals(0, contents.size());
    }

    @Test
    void testFormatSingleUserMessage() {
        Msg userMsg =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Hello").build()))
                        .build();

        List<Content> contents = formatter.format(List.of(userMsg));

        assertNotNull(contents);
        assertTrue(contents.size() >= 1);
    }

    @Test
    void testFormatMultiAgentConversationKeepsDocumentBlock() {
        Msg agent1 =
                Msg.builder()
                        .name("Agent1")
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Please read this").build(),
                                        DocumentBlock.builder()
                                                .name("report.pdf")
                                                .mimeType("application/pdf")
                                                .source(
                                                        Base64Source.builder()
                                                                .data("JVBERi0xLjQ=")
                                                                .mediaType("application/pdf")
                                                                .build())
                                                .build()))
                        .build();

        List<Content> contents = formatter.format(List.of(agent1));

        boolean hasInlinePdf =
                contents.stream()
                        .flatMap(content -> content.parts().orElse(List.of()).stream())
                        .anyMatch(
                                part ->
                                        part.inlineData().isPresent()
                                                && "application/pdf"
                                                        .equals(
                                                                part.inlineData()
                                                                        .get()
                                                                        .mimeType()
                                                                        .orElse("")));
        assertTrue(hasInlinePdf, "Document must survive merging as inline data");
    }

    @Test
    void testFormatToolSequencePreservesOutputAndErrorKeys() {
        // Verify multi-agent conversation history transitions cleanly into TOOL_SEQUENCE while
        // preserving per-call "error" and "output" FunctionResponse keys.
        Msg userMsg =
                Msg.builder()
                        .name("Alice")
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Check status").build()))
                        .build();
        Msg assistantMsg =
                Msg.builder()
                        .name("Assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_err")
                                                .name("query_db")
                                                .input(Map.of())
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("call_ok")
                                                .name("health")
                                                .input(Map.of())
                                                .build()))
                        .build();
        Msg errorResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_err")
                                                .name("query_db")
                                                .state(ToolResultState.ERROR)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Timeout")
                                                                        .build()))
                                                .build()))
                        .build();
        Msg okResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_ok")
                                                .name("health")
                                                .state(ToolResultState.SUCCESS)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("healthy")
                                                                        .build()))
                                                .build()))
                        .build();

        List<Content> contents =
                formatter.format(List.of(userMsg, assistantMsg, errorResult, okResult));

        assertEquals(3, contents.size());
        assertTrue(
                contents.get(0)
                        .parts()
                        .orElseThrow()
                        .get(0)
                        .text()
                        .orElse("")
                        .contains("<history>"));
        assertEquals("model", contents.get(1).role().orElseThrow());
        assertEquals("user", contents.get(2).role().orElseThrow());

        List<Part> responseParts = contents.get(2).parts().orElseThrow();
        assertEquals(2, responseParts.size());

        var first = responseParts.get(0).functionResponse().orElseThrow();
        assertEquals("call_err", first.id().orElseThrow());
        assertEquals("query_db", first.name().orElseThrow());
        assertEquals(Map.of("error", "Timeout"), first.response().orElseThrow());

        var second = responseParts.get(1).functionResponse().orElseThrow();
        assertEquals("call_ok", second.id().orElseThrow());
        assertEquals("health", second.name().orElseThrow());
        assertEquals(Map.of("output", "healthy"), second.response().orElseThrow());
    }
}
