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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.gaos.models.interactions.AudioContent;
import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.DocumentContent;
import com.google.genai.gaos.models.interactions.FunctionResultSubcontent;
import com.google.genai.gaos.models.interactions.ImageContent;
import com.google.genai.gaos.models.interactions.VideoContent;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("unit")
class InteractionsMediaConverterTest {

    @Test
    void testConvertBase64ImageAudioVideoAndDocumentBlocks() {
        Content image =
                InteractionsMediaConverter.toContent(
                        ImageBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("image/png")
                                                .data("aGVsbG8=")
                                                .build())
                                .build());
        ImageContent img = assertInstanceOf(ImageContent.class, image);
        assertEquals("aGVsbG8=", img.data().orElseThrow());
        assertEquals("image/png", img.mimeType().orElseThrow().value());

        Content audio =
                InteractionsMediaConverter.toContent(
                        AudioBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("audio/mp3")
                                                .data("YXVkaW8=")
                                                .build())
                                .build());
        AudioContent aud = assertInstanceOf(AudioContent.class, audio);
        assertEquals("YXVkaW8=", aud.data().orElseThrow());
        assertEquals("audio/mp3", aud.mimeType().orElseThrow().value());

        Content video =
                InteractionsMediaConverter.toContent(
                        VideoBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("video/mp4")
                                                .data("dmlkZW8=")
                                                .build())
                                .build());
        VideoContent vid = assertInstanceOf(VideoContent.class, video);
        assertEquals("dmlkZW8=", vid.data().orElseThrow());
        assertEquals("video/mp4", vid.mimeType().orElseThrow().value());

        Content doc =
                InteractionsMediaConverter.toContent(
                        DocumentBlock.builder()
                                .mimeType("application/pdf")
                                .source(
                                        Base64Source.builder()
                                                .mediaType("application/pdf")
                                                .data("cGRm")
                                                .build())
                                .build());
        DocumentContent documentContent = assertInstanceOf(DocumentContent.class, doc);
        assertEquals("cGRm", documentContent.data().orElseThrow());
        assertEquals("application/pdf", documentContent.mimeType().orElseThrow().value());
    }

    @Test
    void testConvertRemoteUrlsAndMimeInference() {
        ImageContent image =
                assertInstanceOf(
                        ImageContent.class,
                        InteractionsMediaConverter.toContent(
                                ImageBlock.builder()
                                        .source(
                                                new URLSource(
                                                        "https://example.com/photo.jpg?token=abc"))
                                        .build()));
        assertEquals("https://example.com/photo.jpg?token=abc", image.uri().orElseThrow());
        assertEquals("image/jpeg", image.mimeType().orElseThrow().value());

        DocumentContent pdf =
                assertInstanceOf(
                        DocumentContent.class,
                        InteractionsMediaConverter.toContent(
                                DataBlock.builder()
                                        .source(
                                                new URLSource(
                                                        "https://example.com/signed",
                                                        "application/pdf"))
                                        .build()));
        assertEquals("https://example.com/signed", pdf.uri().orElseThrow());
        assertEquals("application/pdf", pdf.mimeType().orElseThrow().value());
    }

    @Test
    void testConvertLocalFileToBase64(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("sample.png");
        byte[] raw = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(file, raw);

        ImageContent image =
                assertInstanceOf(
                        ImageContent.class,
                        InteractionsMediaConverter.toContent(
                                ImageBlock.builder()
                                        .source(new URLSource(file.toUri().toString()))
                                        .build()));
        assertEquals(Base64.getEncoder().encodeToString(raw), image.data().orElseThrow());
        assertEquals("image/png", image.mimeType().orElseThrow().value());

        FunctionResultSubcontent subcontent =
                InteractionsMediaConverter.toFunctionResultSubcontent(
                        DataBlock.builder()
                                .source(
                                        Base64Source.builder()
                                                .mediaType("image/webp")
                                                .data("d2VicA==")
                                                .build())
                                .build());
        assertInstanceOf(ImageContent.class, subcontent);
    }

    @Test
    void testRejectsMissingMimeMissingFileAndUnsupportedSources() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        InteractionsMediaConverter.toContent(
                                DataBlock.builder()
                                        .source(new URLSource("https://example.com/no-extension"))
                                        .build()));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        InteractionsMediaConverter.toContent(
                                ImageBlock.builder()
                                        .source(new URLSource("file:///nonexistent/missing.png"))
                                        .build()));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        InteractionsMediaConverter.toContent(
                                DocumentBlock.builder()
                                        .mimeType("application/pdf")
                                        .source(new FileIdSource("dashscope", "file_123"))
                                        .build()));

        IllegalArgumentException textEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                InteractionsMediaConverter.toContent(
                                        TextBlock.builder().text("hi").build()));
        assertTrue(textEx.getMessage().contains("Unsupported media content block type"));
    }
}
