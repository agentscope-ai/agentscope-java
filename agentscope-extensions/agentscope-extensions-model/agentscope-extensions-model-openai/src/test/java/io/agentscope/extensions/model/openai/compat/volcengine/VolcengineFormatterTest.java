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
package io.agentscope.extensions.model.openai.compat.volcengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("VolcengineFormatter Unit Tests")
class VolcengineFormatterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final VolcengineFormatter formatter = new VolcengineFormatter();

    private static Msg assistant(ContentBlock... blocks) {
        return Msg.builder().role(MsgRole.ASSISTANT).content(List.of(blocks)).build();
    }

    private static Msg user(ContentBlock... blocks) {
        return Msg.builder().role(MsgRole.USER).content(List.of(blocks)).build();
    }

    @Test
    @DisplayName("Joins all thinking blocks into reasoning_content")
    void multiThinkingJoin() {
        Msg msg =
                assistant(
                        ThinkingBlock.builder().thinking("A").build(),
                        ThinkingBlock.builder().thinking("B").build(),
                        ToolUseBlock.builder()
                                .id("call_1")
                                .name("get_weather")
                                .input(Map.of("city", "BJ"))
                                .content("{\"city\":\"BJ\"}")
                                .build());
        OpenAIMessage out = formatter.format(List.of(msg)).get(0);
        assertEquals("A\nB", out.getReasoningContent());
        assertEquals(1, out.getToolCalls().size());
        assertEquals("call_1", out.getToolCalls().get(0).getId());
    }

    @Test
    void multiThinkingRetainsEmptyMiddleBlock() {
        Msg msg =
                assistant(
                        ThinkingBlock.builder().thinking("A").build(),
                        ThinkingBlock.builder().thinking("").build(),
                        ThinkingBlock.builder().thinking("B").build());
        assertEquals("A\n\nB", formatter.format(List.of(msg)).get(0).getReasoningContent());
    }

    @Test
    @DisplayName("Single thinking block replays its text")
    void singleThinkingParity() {
        Msg msg =
                assistant(
                        ThinkingBlock.builder().thinking("only").build(),
                        TextBlock.builder().text("answer").build());
        OpenAIMessage out = formatter.format(List.of(msg)).get(0);
        assertEquals("only", out.getReasoningContent());
    }

    @Test
    @DisplayName("No thinking omits reasoning_content")
    void noThinkingOmits() {
        Msg msg = assistant(TextBlock.builder().text("answer").build());
        OpenAIMessage out = formatter.format(List.of(msg)).get(0);
        assertNull(out.getReasoningContent());
    }

    @Test
    @DisplayName("Remote URL audio becomes input_audio.url, not a text placeholder")
    void remoteUrlAudio() throws Exception {
        Msg msg =
                user(
                        TextBlock.builder().text("transcribe").build(),
                        AudioBlock.builder()
                                .source(new URLSource("https://example.com/a.mp3", "audio/mpeg"))
                                .build());
        OpenAIMessage out = formatter.format(List.of(msg)).get(0);
        List<OpenAIContentPart> parts = out.getContentAsList();
        assertEquals(2, parts.size());
        assertEquals("text", parts.get(0).getType());
        assertEquals("input_audio", parts.get(1).getType());
        ArkInputAudio audio = assertInstanceOf(ArkInputAudio.class, parts.get(1).getInputAudio());
        assertEquals("https://example.com/a.mp3", audio.getUrl());
        assertEquals("mp3", audio.getFormat());
        assertNull(audio.getData());

        JsonNode json = MAPPER.readTree(JsonUtils.getJsonCodec().toJson(out));
        JsonNode part = json.get("content").get(1).get("input_audio");
        assertEquals("https://example.com/a.mp3", part.get("url").asText());
        assertTrue(part.get("data") == null || part.get("data").isNull());
        assertTrue(!json.toString().contains("[Audio URL"));
    }

    @Test
    @DisplayName("Base64 AAC maps to format aac")
    void base64Aac() {
        Msg msg = user(AudioBlock.builder().source(new Base64Source("audio/aac", "Zm9v")).build());
        OpenAIContentPart part = formatter.format(List.of(msg)).get(0).getContentAsList().get(0);
        ArkInputAudio audio = assertInstanceOf(ArkInputAudio.class, part.getInputAudio());
        assertEquals("Zm9v", audio.getData());
        assertEquals("aac", audio.getFormat());
        assertNull(audio.getUrl());
    }

    @Test
    @DisplayName("Base64 MP4 maps to format m4a")
    void base64M4a() {
        Msg msg = user(AudioBlock.builder().source(new Base64Source("audio/mp4", "Zm9v")).build());
        OpenAIContentPart part = formatter.format(List.of(msg)).get(0).getContentAsList().get(0);
        assertEquals("m4a", part.getInputAudio().getFormat());
    }

    @Test
    @DisplayName("file:// audio is read and base64-encoded")
    void fileAudio(@TempDir Path tempDir) throws Exception {
        byte[] bytes = new byte[] {1, 2, 3, 4, 5};
        Path file = tempDir.resolve("sample.wav");
        Files.write(file, bytes);
        Msg msg =
                user(
                        AudioBlock.builder()
                                .source(new URLSource(file.toUri().toString(), "audio/wav"))
                                .build());
        OpenAIContentPart part = formatter.format(List.of(msg)).get(0).getContentAsList().get(0);
        ArkInputAudio audio = assertInstanceOf(ArkInputAudio.class, part.getInputAudio());
        assertEquals(Base64.getEncoder().encodeToString(bytes), audio.getData());
        assertEquals("wav", audio.getFormat());
        assertNull(audio.getUrl());
    }

    @Test
    void readsLocalhostAndUppercaseFileUris(@TempDir Path tempDir) throws Exception {
        Path file = Files.writeString(tempDir.resolve("sample audio.wav"), "audio");
        String path = file.toUri().getRawPath();
        for (String url : List.of("file://localhost" + path, "FILE://" + path)) {
            Msg msg = user(new AudioBlock(new URLSource(url, "audio/wav")));
            OpenAIContentPart part =
                    formatter.format(List.of(msg)).get(0).getContentAsList().get(0);
            assertEquals("YXVkaW8=", part.getInputAudio().getData());
            assertEquals("wav", part.getInputAudio().getFormat());
            assertNull(assertInstanceOf(ArkInputAudio.class, part.getInputAudio()).getUrl());
        }
    }

    @Test
    void unreadableFileFailsClearly(@TempDir Path tempDir) {
        String url = tempDir.resolve("missing.wav").toUri().toString();
        Msg msg = user(new AudioBlock(new URLSource(url, "audio/wav")));
        UncheckedIOException error =
                assertThrows(UncheckedIOException.class, () -> formatter.format(List.of(msg)));
        assertEquals("Failed to read local Ark audio", error.getMessage());
    }

    @Test
    void oversizeLocalAudioFailsBeforeReading(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("too-large.wav");
        long maxBytes = 50L * 1024 * 1024;
        try (FileChannel channel =
                FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {0}), maxBytes);
        }
        Msg msg = user(new AudioBlock(new URLSource(file.toUri().toString(), "audio/wav")));
        UncheckedIOException error =
                assertThrows(UncheckedIOException.class, () -> formatter.format(List.of(msg)));
        assertEquals("Failed to read local Ark audio", error.getMessage());
        IOException cause = assertInstanceOf(IOException.class, error.getCause());
        assertTrue(cause.getMessage().contains("File too large"));
    }

    @Test
    void directoryFileUriFailsClearly(@TempDir Path tempDir) {
        Msg msg = user(new AudioBlock(new URLSource(tempDir.toUri().toString(), "audio/wav")));
        UncheckedIOException error =
                assertThrows(UncheckedIOException.class, () -> formatter.format(List.of(msg)));
        assertEquals("Failed to read local Ark audio", error.getMessage());
        IOException cause = assertInstanceOf(IOException.class, error.getCause());
        assertTrue(cause.getMessage().contains("not a regular file"));
    }

    @Test
    void audioReplacementPreservesMixedUserAndToolParts() {
        ContentBlock skippedVideo = new VideoBlock(null);
        ContentBlock unsupported = new AudioBlock(new Base64Source("audio/ogg", "Zm9v"));
        ContentBlock text = TextBlock.builder().text("keep the text").build();
        ContentBlock image =
                new ImageBlock(new URLSource("https://example.com/a.png", "image/png"));
        ContentBlock audio =
                DataBlock.builder()
                        .source(new URLSource("https://example.com/a.mp3", "audio/mpeg"))
                        .build();
        ContentBlock base64Audio = new AudioBlock(new Base64Source("audio/wav", "YmFy"));
        List<ContentBlock> mixed =
                List.of(skippedVideo, unsupported, audio, text, image, base64Audio);

        Msg user = user(mixed.toArray(ContentBlock[]::new));
        Msg tool =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(List.of(ToolResultBlock.of("call_1", "demo", mixed)))
                        .build();
        OpenAIChatFormatter generic = new OpenAIChatFormatter();
        for (Msg msg : List.of(user, tool)) {
            OpenAIMessage formatted = formatter.format(List.of(msg)).get(0);
            List<OpenAIContentPart> parts = formatted.getContentAsList();
            assertEquals(4, parts.size());
            assertEquals(
                    "https://example.com/a.mp3",
                    assertInstanceOf(ArkInputAudio.class, parts.get(0).getInputAudio()).getUrl());
            assertEquals("YmFy", parts.get(3).getInputAudio().getData());
            assertEquals("wav", parts.get(3).getInputAudio().getFormat());
            List<OpenAIContentPart> genericParts =
                    generic.format(List.of(msg)).get(0).getContentAsList();
            assertEquals(
                    JsonUtils.getJsonCodec().toJson(genericParts.subList(2, 4)),
                    JsonUtils.getJsonCodec().toJson(parts.subList(1, 3)));
        }
        assertEquals("call_1", formatter.format(List.of(tool)).get(0).getToolCallId());
    }

    @Test
    void retainsManualCacheControlWhenAudioIsLast() {
        Msg msg =
                user(
                                TextBlock.builder().text("transcribe").build(),
                                new AudioBlock(
                                        new URLSource("https://example.com/a.mp3", "audio/mpeg")))
                        .withMetadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true));
        List<OpenAIContentPart> parts = formatter.format(List.of(msg)).get(0).getContentAsList();
        assertEquals(Map.of("type", "ephemeral"), parts.get(1).getCacheControl());
    }

    @Test
    void skippedToolAudioPreservesTextPartAndItsCacheMarker() {
        ToolResultBlock result =
                ToolResultBlock.of(
                        "call_1",
                        "demo",
                        List.of(
                                TextBlock.builder().text("keep the text").build(),
                                new AudioBlock(new Base64Source("audio/ogg", "Zm9v"))));
        Msg msg =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(List.of(result))
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        OpenAIMessage formatted = formatter.format(List.of(msg)).get(0);
        assertEquals("call_1", formatted.getToolCallId());
        List<OpenAIContentPart> parts = formatted.getContentAsList();
        assertEquals(1, parts.size());
        assertEquals("keep the text", parts.get(0).getText());
        assertEquals(Map.of("type", "ephemeral"), parts.get(0).getCacheControl());
    }

    @Test
    @DisplayName("Unsupported audio MIME is skipped, not mislabeled mp3")
    void unsupportedMimeSkipped() {
        Msg msg = user(AudioBlock.builder().source(new Base64Source("audio/ogg", "Zm9v")).build());
        OpenAIMessage out = formatter.format(List.of(msg)).get(0);
        List<OpenAIContentPart> parts = out.getContentAsList();
        assertTrue(
                parts == null
                        || parts.stream()
                                .noneMatch(
                                        p ->
                                                "input_audio".equals(p.getType())
                                                        && "mp3"
                                                                .equals(
                                                                        p.getInputAudio()
                                                                                .getFormat())));
    }

    @Test
    @DisplayName("ArkInputAudio subclass serializes url through base-typed setter")
    void subclassSerialization() throws Exception {
        OpenAIContentPart part = new OpenAIContentPart();
        part.setType("input_audio");
        ArkInputAudio audio = new ArkInputAudio(null, "mp3");
        audio.setUrl("https://example.com/a.mp3");
        part.setInputAudio(audio);
        JsonNode json = MAPPER.readTree(JsonUtils.getJsonCodec().toJson(part));
        JsonNode input = json.get("input_audio");
        assertEquals("https://example.com/a.mp3", input.get("url").asText());
        assertEquals("mp3", input.get("format").asText());
        assertTrue(input.get("data") == null || input.get("data").isNull());
    }

    @Test
    @DisplayName("Non-audio media turn matches generic OpenAI output")
    void imageVideoParity() {
        Msg msg =
                user(
                        TextBlock.builder().text("compare").build(),
                        ImageBlock.builder()
                                .source(new URLSource("https://example.com/i.png", "image/png"))
                                .build(),
                        VideoBlock.builder()
                                .source(new URLSource("https://example.com/v.mp4", "video/mp4"))
                                .build());
        List<OpenAIMessage> ark = formatter.format(List.of(msg));
        List<OpenAIMessage> generic = new OpenAIChatFormatter().format(List.of(msg));
        assertEquals(
                JsonUtils.getJsonCodec().toJson(generic), JsonUtils.getJsonCodec().toJson(ark));
    }
}
