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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.nio.file.Files;
import java.nio.file.Path;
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

    private static Msg assistant(io.agentscope.core.message.ContentBlock... blocks) {
        return Msg.builder().role(MsgRole.ASSISTANT).content(List.of(blocks)).build();
    }

    private static Msg user(io.agentscope.core.message.ContentBlock... blocks) {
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
