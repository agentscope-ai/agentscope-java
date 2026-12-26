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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import com.google.genai.types.ToolResponse;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Unit tests for GeminiMessageConverter.
 *
 * <p>These tests verify the message conversion logic including:
 * <ul>
 *   <li>Text message conversion</li>
 *   <li>Tool use and tool result conversion</li>
 *   <li>Multimodal content (image, audio, video) conversion</li>
 *   <li>Role mapping (USER/ASSISTANT/SYSTEM to Gemini roles)</li>
 *   <li>Tool result formatting (single vs multiple outputs)</li>
 *   <li>Media block to text reference conversion</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("GeminiMessageConverter Unit Tests")
class GeminiMessageConverterTest {

    private GeminiMessageConverter converter;

    @BeforeEach
    void setUp() {
        converter = new GeminiMessageConverter();
    }

    @Test
    @DisplayName("Should convert empty message list")
    void testConvertEmptyMessages() {
        List<Content> result = converter.convertMessages(new ArrayList<>());

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("Should convert single text message")
    void testConvertSingleTextMessage() {
        Msg msg =
                Msg.builder()
                        .name("user")
                        .content(List.of(TextBlock.builder().text("Hello, world!").build()))
                        .role(MsgRole.USER)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("user", content.role().get());
        assertEquals(1, content.parts().get().size());
        assertEquals("Hello, world!", content.parts().get().get(0).text().get());
    }

    @Test
    @DisplayName("Should convert multiple text messages")
    void testConvertMultipleTextMessages() {
        Msg msg1 =
                Msg.builder()
                        .name("user")
                        .content(List.of(TextBlock.builder().text("First message").build()))
                        .role(MsgRole.USER)
                        .build();

        Msg msg2 =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(TextBlock.builder().text("Second message").build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg1, msg2));

        assertEquals(2, result.size());
        assertEquals("user", result.get(0).role().get());
        assertEquals("model", result.get(1).role().get());
    }

    @Test
    @DisplayName("Should convert ASSISTANT role to 'model'")
    void testConvertAssistantRole() {
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(TextBlock.builder().text("Response").build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals("model", result.get(0).role().get());
    }

    @Test
    @DisplayName("Should convert USER role to 'user'")
    void testConvertUserRole() {
        Msg msg =
                Msg.builder()
                        .name("user")
                        .content(List.of(TextBlock.builder().text("Question").build()))
                        .role(MsgRole.USER)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals("user", result.get(0).role().get());
    }

    @Test
    @DisplayName("Should convert SYSTEM role to 'user'")
    void testConvertSystemRole() {
        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(TextBlock.builder().text("System message").build()))
                        .role(MsgRole.SYSTEM)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals("user", result.get(0).role().get());
    }

    @Test
    @DisplayName("Should convert ToolUseBlock to FunctionCall")
    void testConvertToolUseBlock() {
        Map<String, Object> input = new HashMap<>();
        input.put("query", "test");

        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder().id("call_123").name("search").input(input).build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolUseBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("model", content.role().get());

        Part part = content.parts().get().get(0);
        assertNotNull(part.functionCall().get());
        assertEquals("call_123", part.functionCall().get().id().get());
        assertEquals("search", part.functionCall().get().name().get());
    }

    @Test
    @DisplayName("Should convert ToolResultBlock to independent Content with user role")
    void testConvertToolResultBlock() {
        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("search")
                        .output(List.of(TextBlock.builder().text("Result text").build()))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("user", content.role().get());

        Part part = content.parts().get().get(0);
        assertNotNull(part.functionResponse().get());
        assertEquals("call_123", part.functionResponse().get().id().get());
        assertEquals("search", part.functionResponse().get().name().get());
        assertEquals("Result text", part.functionResponse().get().response().get().get("output"));
    }

    @Test
    @DisplayName("Should format tool result with single output")
    void testToolResultSingleOutput() {
        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(List.of(TextBlock.builder().text("Single output").build()))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertEquals("Single output", output);
    }

    @Test
    @DisplayName("Should format tool result with multiple outputs using dash prefix")
    void testToolResultMultipleOutputs() {
        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(
                                List.of(
                                        TextBlock.builder().text("First output").build(),
                                        TextBlock.builder().text("Second output").build(),
                                        TextBlock.builder().text("Third output").build()))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertEquals("- First output\n- Second output\n- Third output", output);
    }

    @Test
    @DisplayName("Should handle tool result with URL image")
    void testToolResultWithURLImage() {
        ImageBlock imageBlock =
                ImageBlock.builder()
                        .source(URLSource.builder().url("https://example.com/image.png").build())
                        .build();

        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(
                                List.of(
                                        TextBlock.builder().text("Here is the image:").build(),
                                        imageBlock))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(output.contains("Here is the image:"));
        assertTrue(
                output.contains(
                        "The returned image can be found at: https://example.com/image.png"));
    }

    @Test
    @DisplayName("Should handle tool result with Base64 image")
    void testToolResultWithBase64Image() {
        String base64Data = Base64.getEncoder().encodeToString("fake image data".getBytes());

        ImageBlock imageBlock =
                ImageBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType("image/png")
                                        .data(base64Data)
                                        .build())
                        .build();

        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(List.of(imageBlock))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(output.contains("The returned image can be found at:"));
        assertTrue(output.contains("agentscope_"));
        assertTrue(output.contains(".png"));
    }

    @Test
    @DisplayName("Should handle tool result with URL audio")
    void testToolResultWithURLAudio() {
        AudioBlock audioBlock =
                AudioBlock.builder()
                        .source(URLSource.builder().url("https://example.com/audio.mp3").build())
                        .build();

        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(List.of(audioBlock))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(
                output.contains(
                        "The returned audio can be found at: https://example.com/audio.mp3"));
    }

    @Test
    @DisplayName("Should handle tool result with URL video")
    void testToolResultWithURLVideo() {
        VideoBlock videoBlock =
                VideoBlock.builder()
                        .source(URLSource.builder().url("https://example.com/video.mp4").build())
                        .build();

        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(List.of(videoBlock))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(
                output.contains(
                        "The returned video can be found at: https://example.com/video.mp4"));
    }

    @Test
    @DisplayName("Should handle tool result with URL data block")
    void testToolResultWithURLData() {
        DataBlock dataBlock =
                DataBlock.builder()
                        .source(URLSource.builder().url("https://example.com/asset.bin").build())
                        .build();

        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(List.of(dataBlock))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(
                output.contains(
                        "The returned data can be found at: https://example.com/asset.bin"));
    }

    @Test
    @DisplayName("Should handle empty tool result output")
    void testToolResultEmptyOutput() {
        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(new ArrayList<>())
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertEquals("", output);
    }

    @Test
    @DisplayName("A base64 document in a tool result is referenced, never written to disk")
    void testToolResultWithBase64DocumentUsesReference() {
        ToolResultBlock toolResultBlock =
                ToolResultBlock.builder()
                        .id("call_123")
                        .name("tool")
                        .output(
                                List.of(
                                        DocumentBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("application/pdf")
                                                                .data("aGVsbG8gd29ybGQ=")
                                                                .build())
                                                .name("report.pdf")
                                                .mimeType("application/pdf")
                                                .build()))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(List.of(toolResultBlock))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        String output = (String) part.functionResponse().get().response().get().get("output");
        assertTrue(output.contains("[document: report.pdf, application/pdf"), output);
        assertTrue(output.contains("inline base64"), output);
        // The legacy media path hands the model a temp file path on the local disk; documents
        // must not go through it.
        assertFalse(output.contains("can be found at"), output);
    }

    @Test
    @DisplayName("Should convert ImageBlock to inline data part")
    void testConvertImageBlock() {
        String base64Data = Base64.getEncoder().encodeToString("fake image".getBytes());

        ImageBlock imageBlock =
                ImageBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType("image/jpeg")
                                        .data(base64Data)
                                        .build())
                        .build();

        Msg msg =
                Msg.builder().name("user").content(List.of(imageBlock)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals(1, content.parts().get().size());
        // Media converter handles the actual conversion
        assertNotNull(content.parts().get().get(0));
    }

    @Test
    @DisplayName("Should convert AudioBlock to inline data part")
    void testConvertAudioBlock() {
        String base64Data = Base64.getEncoder().encodeToString("fake audio".getBytes());

        AudioBlock audioBlock =
                AudioBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType("audio/wav")
                                        .data(base64Data)
                                        .build())
                        .build();

        Msg msg =
                Msg.builder().name("user").content(List.of(audioBlock)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        assertNotNull(result.get(0).parts().get().get(0));
    }

    @Test
    @DisplayName("Should convert VideoBlock to inline data part")
    void testConvertVideoBlock() {
        String base64Data = Base64.getEncoder().encodeToString("fake video".getBytes());

        VideoBlock videoBlock =
                VideoBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType("video/mp4")
                                        .data(base64Data)
                                        .build())
                        .build();

        Msg msg =
                Msg.builder().name("user").content(List.of(videoBlock)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        assertNotNull(result.get(0).parts().get().get(0));
    }

    @Test
    @DisplayName("Should skip ThinkingBlock")
    void testSkipThinkingBlock() {
        ThinkingBlock thinkingBlock =
                ThinkingBlock.builder().thinking("Internal reasoning").build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(
                                List.of(
                                        thinkingBlock,
                                        TextBlock.builder().text("Visible response").build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals(1, content.parts().get().size());
        assertEquals("Visible response", content.parts().get().get(0).text().get());
    }

    @Test
    @DisplayName("Should skip message with only ThinkingBlock")
    void testSkipMessageWithOnlyThinkingBlock() {
        ThinkingBlock thinkingBlock =
                ThinkingBlock.builder().thinking("Internal reasoning").build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(thinkingBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("Should handle mixed content types")
    void testMixedContentTypes() {
        String base64Data = Base64.getEncoder().encodeToString("fake image".getBytes());

        Msg msg =
                Msg.builder()
                        .name("user")
                        .content(
                                List.of(
                                        TextBlock.builder().text("Here is an image:").build(),
                                        ImageBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("image/png")
                                                                .data(base64Data)
                                                                .build())
                                                .build(),
                                        TextBlock.builder().text("What do you see?").build()))
                        .role(MsgRole.USER)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals(3, content.parts().get().size());
    }

    @Test
    @DisplayName("Should handle message with text and tool use")
    void testMessageWithTextAndToolUse() {
        Map<String, Object> input = new HashMap<>();
        input.put("query", "test");

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(
                                List.of(
                                        TextBlock.builder().text("Let me search for that.").build(),
                                        ToolUseBlock.builder()
                                                .id("call_123")
                                                .name("search")
                                                .input(input)
                                                .build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals(2, content.parts().get().size());
    }

    @Test
    @DisplayName("Should create separate Content for tool result")
    void testSeparateContentForToolResult() {
        Msg msg =
                Msg.builder()
                        .name("system")
                        .content(
                                List.of(
                                        TextBlock.builder().text("Before tool result").build(),
                                        ToolResultBlock.builder()
                                                .id("call_123")
                                                .name("tool")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Result")
                                                                        .build()))
                                                .build(),
                                        TextBlock.builder().text("After tool result").build()))
                        .role(MsgRole.TOOL)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        // Should have 2 Content objects: the message's own text parts first, then the tool
        // result content appended after them so the response always follows the call.
        assertEquals(2, result.size());

        // First content should have text parts before and after
        Content textContent = result.get(0);
        assertEquals("user", textContent.role().get());
        assertEquals(2, textContent.parts().get().size());

        // Second content should be the tool result (appended after the message content)
        Content toolResultContent = result.get(1);
        assertEquals("user", toolResultContent.role().get());
        assertNotNull(toolResultContent.parts().get().get(0).functionResponse().get());
    }

    @Test
    @DisplayName("Should handle consecutive messages with different roles")
    void testConsecutiveMessagesWithDifferentRoles() {
        Msg userMsg =
                Msg.builder()
                        .name("user")
                        .content(List.of(TextBlock.builder().text("Question").build()))
                        .role(MsgRole.USER)
                        .build();

        Msg assistantMsg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(TextBlock.builder().text("Answer").build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        Msg systemMsg =
                Msg.builder()
                        .name("system")
                        .content(List.of(TextBlock.builder().text("System info").build()))
                        .role(MsgRole.SYSTEM)
                        .build();

        List<Content> result = converter.convertMessages(List.of(userMsg, assistantMsg, systemMsg));

        assertEquals(3, result.size());
        assertEquals("user", result.get(0).role().get());
        assertEquals("model", result.get(1).role().get());
        assertEquals("user", result.get(2).role().get());
    }

    @Test
    @DisplayName("Should handle complex conversation flow")
    void testComplexConversationFlow() {
        // User question
        Msg userMsg =
                Msg.builder()
                        .name("user")
                        .content(List.of(TextBlock.builder().text("What's the weather?").build()))
                        .role(MsgRole.USER)
                        .build();

        // Assistant tool call
        Map<String, Object> input = new HashMap<>();
        input.put("location", "Tokyo");

        Msg toolCallMsg =
                Msg.builder()
                        .name("assistant")
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call_123")
                                                .name("get_weather")
                                                .input(input)
                                                .build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        // Tool result
        Msg toolResultMsg =
                Msg.builder()
                        .name("system")
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_123")
                                                .name("get_weather")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Sunny, 25°C")
                                                                        .build()))
                                                .build()))
                        .role(MsgRole.TOOL)
                        .build();

        // Assistant response
        Msg responseMsg =
                Msg.builder()
                        .name("assistant")
                        .content(
                                List.of(
                                        TextBlock.builder()
                                                .text("The weather in Tokyo is sunny with 25°C.")
                                                .build()))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result =
                converter.convertMessages(
                        List.of(userMsg, toolCallMsg, toolResultMsg, responseMsg));

        assertEquals(4, result.size());

        // Verify roles
        assertEquals("user", result.get(0).role().get());
        assertEquals("model", result.get(1).role().get());
        assertEquals("user", result.get(2).role().get()); // tool result
        assertEquals("model", result.get(3).role().get());

        // Verify tool call
        assertNotNull(result.get(1).parts().get().get(0).functionCall().get());
        assertEquals(
                "get_weather",
                result.get(1).parts().get().get(0).functionCall().get().name().get());

        // Verify tool result
        assertNotNull(result.get(2).parts().get().get(0).functionResponse().get());
        assertEquals(
                "Sunny, 25°C",
                result.get(2)
                        .parts()
                        .get()
                        .get(0)
                        .functionResponse()
                        .get()
                        .response()
                        .get()
                        .get("output"));
    }

    @Test
    @DisplayName("Should convert ToolUseBlock with thoughtSignature")
    void testConvertToolUseBlockWithThoughtSignature() {
        Map<String, Object> input = new HashMap<>();
        input.put("query", "test");

        byte[] thoughtSignature = "test-signature".getBytes();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, thoughtSignature);

        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder()
                        .id("call_with_sig")
                        .name("search")
                        .input(input)
                        .metadata(metadata)
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolUseBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("model", content.role().get());

        Part part = content.parts().get().get(0);
        assertNotNull(part.functionCall().get());
        assertEquals("call_with_sig", part.functionCall().get().id().get());
        assertEquals("search", part.functionCall().get().name().get());

        // Verify thought signature is attached to Part
        assertTrue(part.thoughtSignature().isPresent());
        assertArrayEquals(thoughtSignature, part.thoughtSignature().get());
    }

    @Test
    @DisplayName("Should convert ToolUseBlock without thoughtSignature")
    void testConvertToolUseBlockWithoutThoughtSignature() {
        Map<String, Object> input = new HashMap<>();
        input.put("query", "test");

        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder().id("call_no_sig").name("search").input(input).build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolUseBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);

        assertNotNull(part.functionCall().get());
        // Verify thought signature is NOT present
        assertFalse(part.thoughtSignature().isPresent());
    }

    @Test
    @DisplayName("Should handle round-trip of thoughtSignature in function calling flow")
    void testThoughtSignatureRoundTrip() {
        // This test simulates:
        // 1. Model returns function call with thoughtSignature (parsed by ResponseParser)
        // 2. We store it in ToolUseBlock metadata
        // 3. Later we send the function call back with the signature (via MessageConverter)

        Map<String, Object> input = new HashMap<>();
        input.put("location", "Tokyo");

        byte[] signature = "gemini3-thought-sig-abc123".getBytes();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, signature);

        // Simulate assistant message with tool call (as would be constructed from parsed response)
        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder()
                        .id("call_roundtrip")
                        .name("get_weather")
                        .input(input)
                        .metadata(metadata)
                        .build();

        Msg assistantMsg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolUseBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        // Convert to Gemini format (for sending in next request)
        List<Content> result = converter.convertMessages(List.of(assistantMsg));

        // Verify the signature is preserved in the output
        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);

        assertNotNull(part.functionCall().get());
        assertEquals("get_weather", part.functionCall().get().name().get());

        // The signature should be attached to the Part
        assertTrue(part.thoughtSignature().isPresent());
        assertArrayEquals(signature, part.thoughtSignature().get());
    }

    @Test
    @DisplayName("Should use content field when present for tool call arguments")
    void testToolCallUsesContentFieldWhenPresent() {
        // Create a ToolUseBlock with both content (raw string) and input map
        // The content field should be used preferentially
        String rawContent = "{\"city\":\"Beijing\",\"unit\":\"celsius\"}";
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("city", "Shanghai");
        inputMap.put("unit", "fahrenheit");

        ToolUseBlock toolBlock =
                ToolUseBlock.builder()
                        .id("call_content_test")
                        .name("get_weather")
                        .input(inputMap)
                        .content(rawContent)
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);
        assertNotNull(part.functionCall().get());

        // Should use the content field (parsed from raw string) instead of input map
        Map<String, Object> args = part.functionCall().get().args().get();
        assertEquals("Beijing", args.get("city"));
        assertEquals("celsius", args.get("unit"));
    }

    @Test
    @DisplayName("Should fallback to input map when content is null")
    void testToolCallFallbackToInputMapWhenContentNull() {
        // Create a ToolUseBlock with only input map (content is null)
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("city", "Beijing");
        inputMap.put("unit", "celsius");

        ToolUseBlock toolBlock =
                ToolUseBlock.builder()
                        .id("call_fallback_test")
                        .name("get_weather")
                        .input(inputMap)
                        .content(null)
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);
        assertNotNull(part.functionCall().get());

        // Should use the input map since content is null
        Map<String, Object> args = part.functionCall().get().args().get();
        assertEquals("Beijing", args.get("city"));
        assertEquals("celsius", args.get("unit"));
    }

    @Test
    @DisplayName("Should fallback to input map when content is empty")
    void testToolCallFallbackToInputMapWhenContentEmpty() {
        // Create a ToolUseBlock with empty content string
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("city", "Shanghai");
        inputMap.put("unit", "fahrenheit");

        ToolUseBlock toolBlock =
                ToolUseBlock.builder()
                        .id("call_empty_content_test")
                        .name("get_weather")
                        .input(inputMap)
                        .content("")
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);
        assertNotNull(part.functionCall().get());

        // Should use the input map since content is empty
        Map<String, Object> args = part.functionCall().get().args().get();
        assertEquals("Shanghai", args.get("city"));
        assertEquals("fahrenheit", args.get("unit"));
    }

    @Test
    @DisplayName("Should fallback to input map when content is invalid JSON")
    void testToolCallFallbackToInputMapWhenContentInvalidJson() {
        // Create a ToolUseBlock with invalid JSON content
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("city", "Tokyo");
        inputMap.put("unit", "celsius");

        ToolUseBlock toolBlock =
                ToolUseBlock.builder()
                        .id("call_invalid_json_test")
                        .name("get_weather")
                        .input(inputMap)
                        .content("{invalid json}")
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(toolBlock))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Part part = result.get(0).parts().get().get(0);
        assertNotNull(part.functionCall().get());

        // Should fallback to input map since content is invalid JSON
        Map<String, Object> args = part.functionCall().get().args().get();
        assertEquals("Tokyo", args.get("city"));
        assertEquals("celsius", args.get("unit"));
    }

    @Test
    @DisplayName(
            "Should keep inline server tool call and result in the model message (regression:"
                    + " previously split and reordered)")
    void testConvertAssistantMessageWithInlineServerToolResult() {
        // Blocks exactly as produced by GeminiResponseParser from a response that contains a
        // server-side tool call with its inline result plus a local function call.
        ToolUseBlock serverToolUse =
                ToolUseBlock.builder()
                        .id("call_277215")
                        .name("GOOGLE_SEARCH_WEB")
                        .input(Map.of("queries", List.of("southernmost city in China")))
                        .metadata(Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true))
                        .build();

        ToolResponse serverToolResponse =
                ToolResponse.builder()
                        .id("call_277215")
                        .toolType("GOOGLE_SEARCH_WEB")
                        .response(Map.of("search_suggestions", "southernmost city in China"))
                        .build();

        ToolResultBlock serverToolResult =
                ToolResultBlock.builder()
                        .id("call_277215")
                        .name("GOOGLE_SEARCH_WEB")
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_SERVER_TOOL_RESPONSE,
                                        serverToolResponse.toJson(),
                                        ToolUseBlock.METADATA_THOUGHT_SIGNATURE,
                                        "server-result-signature".getBytes()))
                        .output(
                                TextBlock.builder()
                                        .text(
                                                "{\"search_suggestions\":\"southernmost city in"
                                                        + " China\"}")
                                        .build())
                        .build();

        ToolUseBlock localToolUse =
                ToolUseBlock.builder()
                        .id("call_277275")
                        .name("getWeather")
                        .input(Map.of("location", "Sansha, China"))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(serverToolUse, serverToolResult, localToolUse))
                        .role(MsgRole.ASSISTANT)
                        .build();

        // Format for the next request; must not throw (regression: convertValue(String, Map)
        // previously raised IllegalArgumentException on the serialized response JSON).
        List<Content> result = converter.convertMessages(List.of(msg));

        // Gemini requires the original candidate content to be circulated as one model message:
        // toolCall, toolResponse and functionCall stay together and retain their signatures.
        assertEquals(1, result.size(), "One model content expected");

        Content modelContent = result.get(0);
        assertEquals("model", modelContent.role().get());
        List<Part> modelParts = modelContent.parts().get();
        assertEquals(3, modelParts.size(), "toolCall, toolResponse and functionCall expected");

        Part toolCallPart = modelParts.get(0);
        assertTrue(toolCallPart.toolCall().isPresent());
        assertEquals("call_277215", toolCallPart.toolCall().get().id().get());
        assertEquals(
                "GOOGLE_SEARCH_WEB", toolCallPart.toolCall().get().toolType().get().toString());

        Part toolResponsePart = modelParts.get(1);
        assertTrue(toolResponsePart.toolResponse().isPresent());
        ToolResponse toolResponse = toolResponsePart.toolResponse().get();
        assertEquals("call_277215", toolResponse.id().get());
        assertEquals("GOOGLE_SEARCH_WEB", toolResponse.toolType().get().toString());
        assertArrayEquals(
                "server-result-signature".getBytes(),
                toolResponsePart.thoughtSignature().orElseThrow());
        assertEquals(
                "southernmost city in China",
                toolResponse.response().get().get("search_suggestions"));

        Part functionCallPart = modelParts.get(2);
        assertTrue(functionCallPart.functionCall().isPresent());
        assertEquals("getWeather", functionCallPart.functionCall().get().name().get());
    }

    @Test
    @DisplayName("Should skip server tool result without raw metadata")
    void testConvertServerToolResultWithNonJsonOutput() {
        ToolResultBlock serverToolResult =
                ToolResultBlock.builder()
                        .id("call_1")
                        .name("GOOGLE_SEARCH_WEB")
                        .metadata(Map.of(ToolResultBlock.METADATA_SERVER_TOOL, true))
                        .output(TextBlock.builder().text("plain text result").build())
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(serverToolResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(0, result.size());
    }

    @Test
    @DisplayName("Should keep server tool response parseable with realistic Gemini payload")
    void testConvertServerToolResultWithSearchSuggestionsHtml() {
        // Mirrors the real GOOGLE_SEARCH_WEB toolResponse payload shape
        String htmlSuggestions =
                "<div class=\"container\">\n"
                        + "  <a class=\"chip\""
                        + " href=\"https://www.google.com/search?q=southernmost+city+in+China\">"
                        + "southernmost city in China</a>\n"
                        + "</div>";
        String json =
                JsonUtils.getJsonCodec().toJson(Map.of("search_suggestions", htmlSuggestions));
        ToolResponse original =
                ToolResponse.builder()
                        .id("call_2")
                        .toolType("GOOGLE_SEARCH_WEB")
                        .response(Map.of("search_suggestions", htmlSuggestions))
                        .build();

        ToolResultBlock serverToolResult =
                ToolResultBlock.builder()
                        .id("call_2")
                        .name("GOOGLE_SEARCH_WEB")
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_SERVER_TOOL_RESPONSE,
                                        original.toJson()))
                        .output(TextBlock.builder().text(json).build())
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(serverToolResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        ToolResponse toolResponse = part.toolResponse().get();
        assertEquals(htmlSuggestions, toolResponse.response().get().get("search_suggestions"));
    }

    @Test
    @DisplayName("Should convert code execution blocks back to Gemini parts")
    void testConvertCodeExecutionBlocks() {
        ToolUseBlock executableCode =
                ToolUseBlock.builder()
                        .id("code-execution-1")
                        .name("CODE_EXECUTION")
                        .input(Map.of("language", "PYTHON", "code", "print(1 + 1)"))
                        .metadata(
                                Map.of(
                                        ToolUseBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true,
                                        ToolUseBlock.METADATA_THOUGHT_SIGNATURE,
                                        "code-signature".getBytes()))
                        .build();

        CodeExecutionResult original =
                CodeExecutionResult.builder()
                        .id("code-execution-1")
                        .outcome(Outcome.Known.OUTCOME_OK)
                        .output("2")
                        .build();

        ToolResultBlock codeExecutionResult =
                ToolResultBlock.builder()
                        .id("code-execution-1")
                        .name("CODE_EXECUTION")
                        .output(TextBlock.builder().text("2").build())
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION_RESULT,
                                        original.toJson(),
                                        ToolUseBlock.METADATA_THOUGHT_SIGNATURE,
                                        "result-signature".getBytes()))
                        .build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(executableCode, codeExecutionResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        List<Part> parts = result.get(0).parts().get();
        assertEquals(2, parts.size());

        Part executableCodePart = parts.get(0);
        assertTrue(executableCodePart.executableCode().isPresent());
        assertEquals("code-execution-1", executableCodePart.executableCode().get().id().get());
        assertEquals(
                "PYTHON", executableCodePart.executableCode().get().language().get().toString());
        assertEquals(
                "print(1 + 1)", executableCodePart.executableCode().get().code().orElseThrow());
        assertArrayEquals(
                "code-signature".getBytes(), executableCodePart.thoughtSignature().orElseThrow());

        Part resultPart = parts.get(1);
        assertTrue(resultPart.codeExecutionResult().isPresent());
        assertEquals("code-execution-1", resultPart.codeExecutionResult().get().id().get());
        assertEquals(
                "OUTCOME_OK", resultPart.codeExecutionResult().get().outcome().get().toString());
        assertEquals("2", resultPart.codeExecutionResult().get().output().orElseThrow());
        assertArrayEquals(
                "result-signature".getBytes(), resultPart.thoughtSignature().orElseThrow());
    }

    @Test
    @DisplayName("Should restore server tool result signature after JSON persistence")
    void testServerToolResultSignatureRestoredAfterJsonRoundTrip() {
        ToolResponse original =
                ToolResponse.builder()
                        .id("server-result-1")
                        .toolType("GOOGLE_SEARCH_WEB")
                        .response(Map.of("result", "ok"))
                        .build();

        ToolResultBlock serverToolResult =
                ToolResultBlock.builder()
                        .id("server-result-1")
                        .name("GOOGLE_SEARCH_WEB")
                        .output(TextBlock.builder().text("{\"result\":\"ok\"}").build())
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_SERVER_TOOL_RESPONSE,
                                        original.toJson(),
                                        ToolUseBlock.METADATA_THOUGHT_SIGNATURE,
                                        "persisted-signature".getBytes()))
                        .build();
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(serverToolResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        Msg roundTripped =
                JsonUtils.getJsonCodec().fromJson(JsonUtils.getJsonCodec().toJson(msg), Msg.class);

        List<Content> result = converter.convertMessages(List.of(roundTripped));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.toolResponse().isPresent());
        assertArrayEquals("persisted-signature".getBytes(), part.thoughtSignature().orElseThrow());
    }

    @Test
    @DisplayName("Should restore server tool response from raw metadata")
    void testServerToolResponseRestoredFromRawMetadata() {
        ToolResponse original =
                ToolResponse.builder()
                        .id("raw-server-response")
                        .toolType("GOOGLE_SEARCH_WEB")
                        .response(Map.of("search_suggestions", "raw response"))
                        .build();

        ToolResultBlock serverToolResult =
                ToolResultBlock.builder()
                        .id("raw-server-response")
                        .name("GOOGLE_SEARCH_WEB")
                        .output(TextBlock.builder().text("corrupted display text").build())
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_SERVER_TOOL_RESPONSE,
                                        original.toJson()))
                        .build();
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(serverToolResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.toolResponse().isPresent());
        assertEquals("raw-server-response", part.toolResponse().get().id().orElseThrow());
        assertEquals(
                "GOOGLE_SEARCH_WEB", part.toolResponse().get().toolType().orElseThrow().toString());
        assertEquals(
                "raw response",
                part.toolResponse().get().response().orElseThrow().get("search_suggestions"));
    }

    @Test
    @DisplayName("Should restore code execution result from raw metadata")
    void testCodeExecutionResultRestoredFromRawMetadata() {
        CodeExecutionResult original =
                CodeExecutionResult.builder()
                        .id("raw-code-result")
                        .outcome(Outcome.Known.OUTCOME_OK)
                        .output("42")
                        .build();

        ToolResultBlock codeResult =
                ToolResultBlock.builder()
                        .id("raw-code-result")
                        .name("CODE_EXECUTION")
                        .output(TextBlock.builder().text("corrupted display text").build())
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION_RESULT,
                                        original.toJson()))
                        .build();
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(codeResult))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.codeExecutionResult().isPresent());
        assertEquals("raw-code-result", part.codeExecutionResult().get().id().orElseThrow());
        assertEquals(
                "OUTCOME_OK", part.codeExecutionResult().get().outcome().orElseThrow().toString());
        assertEquals("42", part.codeExecutionResult().get().output().orElseThrow());
    }

    @Test
    @DisplayName("Should convert a base64 DocumentBlock to inline data")
    void testConvertBase64DocumentBlock() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .data(
                                                Base64.getEncoder()
                                                        .encodeToString("%PDF-1.4".getBytes()))
                                        .mediaType("application/pdf")
                                        .build())
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.inlineData().isPresent());
        assertEquals("application/pdf", part.inlineData().get().mimeType().orElseThrow());
    }

    @Test
    @DisplayName("Should convert a provider file id DocumentBlock to file data")
    void testConvertFileIdDocumentBlock() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "files/abc123"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.fileData().isPresent());
        assertEquals(
                "https://generativelanguage.googleapis.com/v1beta/files/abc123",
                part.fileData().get().fileUri().orElseThrow());
        assertEquals("application/pdf", part.fileData().get().mimeType().orElseThrow());
    }

    @Test
    @DisplayName("Should infer the MIME type from the name when a file id document omits it")
    void testConvertFileIdDocumentBlockWithoutMimeType() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "files/abc123"))
                        .name("report.pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.fileData().isPresent(), "fileData must carry a MIME type to be accepted");
        assertEquals("application/pdf", part.fileData().get().mimeType().orElseThrow());
    }

    @Test
    @DisplayName(
            "Should fall back to a placeholder when a file id document has no usable MIME type")
    void testConvertFileIdDocumentBlockWithoutResolvableMimeType() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "files/abc123"))
                        .name("mystery")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.fileData().isEmpty(), "an untyped fileData part is rejected by the API");
        assertEquals("[Document - unsupported MIME type: mystery]", part.text().orElseThrow());
    }

    @Test
    @DisplayName("Should degrade when a URL document cannot be read")
    void testUnreadableUrlDocumentBlockDegrades() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new URLSource("/agentscope-nonexistent/report.pdf"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.inlineData().isEmpty(), "an unreadable file must not be sent as bytes");
        assertEquals("[Document - not readable: report.pdf]", part.text().orElseThrow());
    }

    @Test
    @DisplayName("Should fall back to a placeholder for a file id that is not a URI")
    void testConvertFileIdDocumentBlockWithUnusableFileId() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "fileid://abc"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.fileData().isEmpty());
        assertEquals("[Document - not supported by Gemini: report.pdf]", part.text().orElseThrow());
    }

    @Test
    @DisplayName("Should pass through a full file URI unchanged")
    void testConvertFileIdDocumentBlockWithFullUri() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(
                                new FileIdSource(
                                        "gemini",
                                        "https://generativelanguage.googleapis.com/v1beta/files/x1"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(
                "https://generativelanguage.googleapis.com/v1beta/files/x1",
                result.get(0).parts().get().get(0).fileData().get().fileUri().orElseThrow());
    }

    @Test
    @DisplayName("Should fall back to a text placeholder for a foreign provider file id")
    void testConvertFileIdDocumentBlockFromAnotherProvider() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("dashscope", "file-abc"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertEquals("[Document - not supported by Gemini: report.pdf]", part.text().orElseThrow());
        assertTrue(part.fileData().isEmpty());
    }

    @Test
    @DisplayName("Should fall back to a placeholder when the document MIME type is unknown")
    void testDocumentBlockWithUnresolvableMimeTypeFallsBackToPlaceholder() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(URLSource.builder().url("https://example.com/report.docx").build())
                        .name("report.docx")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(
                part.text().orElse("").contains("[Document - unsupported MIME type: report.docx]"));
    }

    @Test
    @DisplayName("Should degrade a document whose declared MIME type the API cannot read")
    void testDocumentBlockWithDeclaredUnsupportedMimeTypeDegrades() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType(
                                                "application/vnd.openxmlformats-officedocument"
                                                        + ".wordprocessingml.document")
                                        .data("aGVsbG8=")
                                        .build())
                        .name("report.docx")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(
                part.inlineData().isEmpty(),
                "an unlisted document type is rejected by the API; it must not be inlined");
        assertTrue(
                part.text().orElse("").contains("[Document - unsupported MIME type: report.docx]"));
    }

    @Test
    @DisplayName("Should degrade a file id document whose declared MIME type the API cannot read")
    void testFileIdDocumentBlockWithDeclaredUnsupportedMimeTypeDegrades() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "files/abc123"))
                        .name("report.docx")
                        .mimeType("application/msword")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.fileData().isEmpty());
        assertTrue(
                part.text().orElse("").contains("[Document - unsupported MIME type: report.docx]"));
    }

    @Test
    @DisplayName("Should accept a supported document MIME type that carries parameters")
    void testDocumentBlockWithMimeTypeParametersStillInlines() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType("application/pdf; charset=binary")
                                        .data(Base64.getEncoder().encodeToString(new byte[] {1}))
                                        .build())
                        .name("report.pdf")
                        .build();
        Msg msg = Msg.builder().name("user").content(List.of(document)).role(MsgRole.USER).build();

        List<Content> result = converter.convertMessages(List.of(msg));

        Part part = result.get(0).parts().get().get(0);
        assertTrue(part.inlineData().isPresent());
        assertEquals(
                "application/pdf; charset=binary",
                part.inlineData().get().mimeType().orElseThrow());
    }

    @Test
    @DisplayName("Should inline officially supported text formats such as markdown")
    void testDocumentBlockWithOfficialTextFormatsInlines() {
        for (String mimeType : List.of("text/markdown", "text/x-typescript", "application/json")) {
            DocumentBlock document =
                    DocumentBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType(mimeType)
                                            .data(
                                                    Base64.getEncoder()
                                                            .encodeToString(new byte[] {1}))
                                            .build())
                            .name("notes.md")
                            .build();
            Msg msg =
                    Msg.builder()
                            .name("user")
                            .content(List.of(document))
                            .role(MsgRole.USER)
                            .build();

            List<Content> result = converter.convertMessages(List.of(msg));

            Part part = result.get(0).parts().get().get(0);
            assertTrue(
                    part.inlineData().isPresent(),
                    mimeType + " is listed by the generateContent reference and must be inlined");
        }
    }

    @Test
    @DisplayName("Should keep a text reference for a DocumentBlock outside a user message")
    void testConvertDocumentBlockOutsideUserMessageKeepsReference() {
        DocumentBlock document =
                DocumentBlock.builder()
                        .source(new FileIdSource("gemini", "files/abc123"))
                        .name("report.pdf")
                        .mimeType("application/pdf")
                        .build();
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .content(List.of(TextBlock.builder().text("done").build(), document))
                        .role(MsgRole.ASSISTANT)
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        String text =
                result.get(0).parts().get().stream()
                        .map(part -> part.text().orElse(""))
                        .reduce("", String::concat);
        assertTrue(text.contains("done"));
        // returnDirect tool deliveries put documents on assistant turns; the reference survives
        // so the next round of conversation still names the attachment.
        assertTrue(text.contains("[document: report.pdf, application/pdf"), text);
        assertTrue(
                result.get(0).parts().get().stream()
                        .noneMatch(part -> part.fileData().isPresent()));
    }

    @ParameterizedTest
    @EnumSource(ToolResultState.class)
    @DisplayName("Should map failure ToolResultState values to 'error' key and others to 'output'")
    void testToolResultFailureStatesMapToErrorKey(ToolResultState state) {
        // Use URLSource rather than Base64Source to verify multi-block rendering without writing
        // temporary files to disk.
        ImageBlock urlImage =
                ImageBlock.builder()
                        .source(URLSource.builder().url("https://example.com/diag.png").build())
                        .build();
        Msg msg =
                Msg.builder()
                        .name("system")
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_state")
                                                .name("search")
                                                .state(state)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("diagnostic payload")
                                                                        .build(),
                                                                urlImage))
                                                .build()))
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("user", content.role().orElseThrow());
        List<Part> parts = content.parts().orElseThrow();
        assertEquals(1, parts.size());

        var functionResponse = parts.get(0).functionResponse().orElseThrow();
        assertEquals("call_state", functionResponse.id().orElseThrow());
        assertEquals("search", functionResponse.name().orElseThrow());

        // Omit default so any future ToolResultState addition requires explicit classification.
        String expectedKey =
                switch (state) {
                    case ERROR, DENIED, INTERRUPTED -> "error";
                    case SUCCESS, RUNNING, SUSPENDED -> "output";
                };
        String expectedText =
                "- diagnostic payload\n"
                        + "- The returned image can be found at: https://example.com/diag.png";
        assertEquals(Map.of(expectedKey, expectedText), functionResponse.response().orElseThrow());
    }

    @Test
    @DisplayName(
            "Should preserve per-call 'output' and 'error' keys within one Msg and across merged"
                    + " Msgs")
    void testParallelToolResultsPreserveOutputAndErrorKeys() {
        // Place failure states before SUCCESS both within a single Msg and across consecutive
        // Msgs to ensure key selection is evaluated per block and never sticks across calls.
        Msg intraMsgBatch =
                Msg.builder()
                        .name("system")
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_err")
                                                .name("fetch_orders")
                                                .state(ToolResultState.ERROR)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Connection refused")
                                                                        .build()))
                                                .build(),
                                        ToolResultBlock.builder()
                                                .id("call_ok_1")
                                                .name("fetch_profile")
                                                .state(ToolResultState.SUCCESS)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("200 OK")
                                                                        .build()))
                                                .build()))
                        .build();
        Msg deniedMsg =
                Msg.builder()
                        .name("system")
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_denied")
                                                .name("drop_table")
                                                .state(ToolResultState.DENIED)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Policy denied")
                                                                        .build()))
                                                .build()))
                        .build();
        Msg trailingSuccessMsg =
                Msg.builder()
                        .name("system")
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.builder()
                                                .id("call_ok_2")
                                                .name("audit_log")
                                                .state(ToolResultState.SUCCESS)
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("Recorded")
                                                                        .build()))
                                                .build()))
                        .build();

        List<Content> result =
                converter.convertMessages(List.of(intraMsgBatch, deniedMsg, trailingSuccessMsg));

        assertEquals(1, result.size());
        Content merged = result.get(0);
        assertEquals("user", merged.role().orElseThrow());
        List<Part> parts = merged.parts().orElseThrow();
        assertEquals(4, parts.size());

        var first = parts.get(0).functionResponse().orElseThrow();
        assertEquals("call_err", first.id().orElseThrow());
        assertEquals("fetch_orders", first.name().orElseThrow());
        assertEquals(Map.of("error", "Connection refused"), first.response().orElseThrow());

        var second = parts.get(1).functionResponse().orElseThrow();
        assertEquals("call_ok_1", second.id().orElseThrow());
        assertEquals("fetch_profile", second.name().orElseThrow());
        assertEquals(Map.of("output", "200 OK"), second.response().orElseThrow());

        var third = parts.get(2).functionResponse().orElseThrow();
        assertEquals("call_denied", third.id().orElseThrow());
        assertEquals("drop_table", third.name().orElseThrow());
        assertEquals(Map.of("error", "Policy denied"), third.response().orElseThrow());

        var fourth = parts.get(3).functionResponse().orElseThrow();
        assertEquals("call_ok_2", fourth.id().orElseThrow());
        assertEquals("audit_log", fourth.name().orElseThrow());
        assertEquals(Map.of("output", "Recorded"), fourth.response().orElseThrow());
    }

    @Test
    @DisplayName(
            "Should serialize empty failure output, factory methods, and exact SDK wire JSON"
                    + " without text-prefix false positives")
    void testToolResultFactoriesEmptyFailureAndWireJson() {
        // Identical "Error: ..." text with ERROR vs SUCCESS proves key routing uses ToolResultState
        // rather than inferring failure from output text prefixes.
        ToolResultBlock factoryError =
                ToolResultBlock.error("Invalid query syntax")
                        .withIdAndName("call_factory_err", "sql");
        ToolResultBlock errorLookingSuccess =
                ToolResultBlock.success("Error: Invalid query syntax")
                        .withIdAndName("call_log_ok", "read_log");
        ToolResultBlock emptyInterrupted =
                ToolResultBlock.builder()
                        .id("call_interrupted")
                        .name("long_job")
                        .state(ToolResultState.INTERRUPTED)
                        .output(List.of())
                        .build();
        ToolResultBlock defaultUnsetState =
                ToolResultBlock.builder()
                        .id("call_default")
                        .name("echo")
                        .output(List.of(TextBlock.builder().text("default state").build()))
                        .build();

        Msg msg =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        factoryError,
                                        errorLookingSuccess,
                                        emptyInterrupted,
                                        defaultUnsetState))
                        .build();

        List<Content> result = converter.convertMessages(List.of(msg));

        assertEquals(1, result.size());
        Content content = result.get(0);
        assertEquals("user", content.role().orElseThrow());
        List<Part> parts = content.parts().orElseThrow();
        assertEquals(4, parts.size());

        assertEquals(
                Map.of("error", "Error: Invalid query syntax"),
                parts.get(0).functionResponse().orElseThrow().response().orElseThrow());
        assertEquals(
                Map.of("output", "Error: Invalid query syntax"),
                parts.get(1).functionResponse().orElseThrow().response().orElseThrow());
        assertEquals(
                Map.of("error", ""),
                parts.get(2).functionResponse().orElseThrow().response().orElseThrow());
        assertEquals(
                Map.of("output", "default state"),
                parts.get(3).functionResponse().orElseThrow().response().orElseThrow());

        // Verify the serialized Google GenAI SDK JSON payload carries only the "error" key.
        @SuppressWarnings("unchecked")
        Map<String, Object> wirePartJson =
                JsonUtils.getJsonCodec().fromJson(parts.get(0).toJson(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> wireFunctionResponse =
                (Map<String, Object>) wirePartJson.get("functionResponse");
        assertEquals("call_factory_err", wireFunctionResponse.get("id"));
        assertEquals("sql", wireFunctionResponse.get("name"));
        assertEquals(
                Map.of("error", "Error: Invalid query syntax"),
                wireFunctionResponse.get("response"));
    }

    @Test
    @DisplayName(
            "Should keep failed CodeExecutionResult and ServerTool blocks inline in model Content")
    void testFailedCodeExecutionAndServerToolStayInline() {
        // Provider-executed code execution and server tools must stay inline on the model turn
        // even when their ToolResultState is ERROR, never leaking into local FunctionResponse.
        CodeExecutionResult failedCode =
                CodeExecutionResult.builder()
                        .id("code-err-1")
                        .outcome(Outcome.Known.OUTCOME_FAILED)
                        .output("ZeroDivisionError")
                        .build();
        ToolResultBlock codeErrorBlock =
                ToolResultBlock.builder()
                        .id("code-err-1")
                        .name("CODE_EXECUTION")
                        .state(ToolResultState.ERROR)
                        .output(List.of(TextBlock.builder().text("ZeroDivisionError").build()))
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION_RESULT,
                                        failedCode.toJson()))
                        .build();

        ToolResponse serverErrorResponse =
                ToolResponse.builder()
                        .id("srv-err-1")
                        .toolType("GOOGLE_SEARCH_WEB")
                        .response(Map.of("status", "quota_exceeded"))
                        .build();
        ToolResultBlock serverErrorBlock =
                ToolResultBlock.builder()
                        .id("srv-err-1")
                        .name("GOOGLE_SEARCH_WEB")
                        .state(ToolResultState.ERROR)
                        .output(List.of(TextBlock.builder().text("quota_exceeded").build()))
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_SERVER_TOOL_RESPONSE,
                                        serverErrorResponse.toJson()))
                        .build();

        Msg assistantMsg =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(List.of(codeErrorBlock, serverErrorBlock))
                        .build();

        List<Content> result = converter.convertMessages(List.of(assistantMsg));

        assertEquals(1, result.size());
        Content modelContent = result.get(0);
        assertEquals("model", modelContent.role().orElseThrow());
        List<Part> parts = modelContent.parts().orElseThrow();
        assertEquals(2, parts.size());

        assertTrue(parts.get(0).codeExecutionResult().isPresent());
        assertFalse(parts.get(0).functionResponse().isPresent());
        assertEquals(
                "OUTCOME_FAILED",
                parts.get(0)
                        .codeExecutionResult()
                        .orElseThrow()
                        .outcome()
                        .orElseThrow()
                        .toString());

        assertTrue(parts.get(1).toolResponse().isPresent());
        assertFalse(parts.get(1).functionResponse().isPresent());
        assertEquals("srv-err-1", parts.get(1).toolResponse().orElseThrow().id().orElseThrow());
    }
}
