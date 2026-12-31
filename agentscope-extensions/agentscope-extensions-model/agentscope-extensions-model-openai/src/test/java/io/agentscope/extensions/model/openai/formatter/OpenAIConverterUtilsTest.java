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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.URLSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for OpenAIConverterUtils.
 */
class OpenAIConverterUtilsTest {

    @Test
    void testConvertImageSourceToUrlWithURLSource() {
        URLSource source = new URLSource("https://example.com/image.png");
        String result = OpenAIConverterUtils.convertImageSourceToUrl(source);
        assertEquals("https://example.com/image.png", result);
    }

    @Test
    void testConvertImageSourceToUrlWithBase64Source() {
        Base64Source source = new Base64Source("image/jpeg", "data123");
        String result = OpenAIConverterUtils.convertImageSourceToUrl(source);
        assertEquals("data:image/jpeg;base64,data123", result);
    }

    @Test
    void testConvertImageSourceToUrlWithBase64SourceDefaultMediaType() {
        // When media type is not provided in the data, it defaults to image/png
        Base64Source source = new Base64Source("image/png", "data456");
        String result = OpenAIConverterUtils.convertImageSourceToUrl(source);
        assertEquals("data:image/png;base64,data456", result);
    }

    @Test
    void testConvertImageSourceToUrlWithNullSource() {
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenAIConverterUtils.convertImageSourceToUrl(null));
    }

    @Test
    void testConvertImageSourceToUrlWithEmptyURLSource() {
        URLSource source = new URLSource("");
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenAIConverterUtils.convertImageSourceToUrl(source));
    }

    @Test
    void testConvertImageSourceToUrlWithEmptyBase64Source() {
        Base64Source source = new Base64Source("image/png", "");
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenAIConverterUtils.convertImageSourceToUrl(source));
    }

    @Test
    void testDetectAudioFormatWav() {
        String result = OpenAIConverterUtils.detectAudioFormat("audio/wav");
        assertEquals("wav", result);
    }

    @Test
    void testDetectAudioFormatMp3() {
        String result = OpenAIConverterUtils.detectAudioFormat("audio/mp3");
        assertEquals("mp3", result);
    }

    @Test
    void testDetectAudioFormatOpus() {
        String result = OpenAIConverterUtils.detectAudioFormat("audio/opus");
        assertEquals("opus", result);
    }

    @Test
    void testDetectAudioFormatFlac() {
        String result = OpenAIConverterUtils.detectAudioFormat("audio/flac");
        assertEquals("flac", result);
    }

    @Test
    void testDetectAudioFormatUnknown() {
        String result = OpenAIConverterUtils.detectAudioFormat("audio/unknown");
        assertEquals("mp3", result);
    }

    @Test
    void testDetectAudioFormatNull() {
        String result = OpenAIConverterUtils.detectAudioFormat(null);
        assertEquals("mp3", result);
    }

    @Test
    void testDetectAudioFormatWithoutPrefix() {
        String result = OpenAIConverterUtils.detectAudioFormat("mp3");
        assertEquals("mp3", result);
    }

    @Test
    void testResolveOpenAiInputAudioFormatWavAndMp3() {
        assertEquals("wav", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/wav"));
        assertEquals("wav", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/x-wav"));
        assertEquals("wav", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/wave"));
        assertEquals("wav", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("WAV"));
        assertEquals("mp3", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/mp3"));
        assertEquals("mp3", OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/mpeg"));
        assertEquals(
                "mp3",
                OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/mpeg; codecs=mp3"));
    }

    @Test
    void testResolveOpenAiInputAudioFormatUnsupportedOrBlank() {
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/flac"));
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/opus"));
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat("audio/wavpack"));
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat("video/mpeg"));
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat(null));
        assertNull(OpenAIConverterUtils.resolveOpenAiInputAudioFormat("   "));
    }

    @Test
    void testLoadUrlToBase64LocalPathAndFileUri(@TempDir Path tempDir) throws Exception {
        Path wav = tempDir.resolve("clip.wav");
        byte[] bytes = "RIFF-fake-wav".getBytes(StandardCharsets.UTF_8);
        Files.write(wav, bytes);
        String expected = Base64.getEncoder().encodeToString(bytes);

        assertEquals(expected, OpenAIConverterUtils.loadUrlToBase64(wav.toString()));
        assertEquals(expected, OpenAIConverterUtils.loadUrlToBase64(wav.toUri().toString()));
    }

    @Test
    void testLoadUrlToBase64RejectsBlankAndUnsupportedScheme() {
        assertThrows(
                IllegalArgumentException.class, () -> OpenAIConverterUtils.loadUrlToBase64(""));
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> OpenAIConverterUtils.loadUrlToBase64("ftp://example.com/a.wav"));
        assertTrue(error.getMessage().contains("HTTP(S)"));
    }

    @Test
    void testLoadUrlToBase64MissingLocalFile(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("missing.wav");
        assertThrows(
                java.io.IOException.class,
                () -> OpenAIConverterUtils.loadUrlToBase64(missing.toString()));
    }

    @Test
    void testLoadUrlToBase64RoutesUppercaseHttpsAsRemoteNotLocalPath() {
        // Uppercase HTTPS must not be treated as a local filesystem path (MediaUtils.isLocalFile
        // only recognizes lowercase http(s) prefixes). Expect a download/network failure, not
        // "File does not exist: HTTPS://...".
        java.io.IOException error =
                assertThrows(
                        java.io.IOException.class,
                        () ->
                                OpenAIConverterUtils.loadUrlToBase64(
                                        "HTTPS://127.0.0.1:1/audio.wav"));
        assertTrue(
                error.getMessage() == null || !error.getMessage().startsWith("File does not exist"),
                () -> "Expected remote download failure, got: " + error.getMessage());
    }
}
