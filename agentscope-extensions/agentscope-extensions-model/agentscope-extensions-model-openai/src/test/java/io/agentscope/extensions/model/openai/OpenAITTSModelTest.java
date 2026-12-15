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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

class OpenAITTSModelTest {
    private HttpServer server;
    private final AtomicReference<JsonNode> body = new AtomicReference<>();

    private String serve(int status, String type, byte[] bytes) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/audio/speech",
                exchange -> {
                    try (exchange) {
                        body.set(
                                JsonUtils.getJsonCodec()
                                        .fromJson(
                                                new String(
                                                        exchange.getRequestBody().readAllBytes(),
                                                        StandardCharsets.UTF_8),
                                                JsonNode.class));
                        exchange.getResponseHeaders().set("Content-Type", type);
                        exchange.sendResponseHeaders(status, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    @Test
    void speechEventsKeepUsageAndInstructions() throws IOException {
        String events =
                """
                data: {"type":"speech.audio.delta","audio":"AQ=="}

                data: {"type":"speech.audio.delta","audio":"Ag=="}

                data: {"type":"speech.audio.done","usage":{"input_tokens":3,"output_tokens":9}}

                """;
        String url = serve(200, "text/event-stream", events.getBytes(StandardCharsets.UTF_8));
        var model =
                new OpenAITTSModel(
                        url, "test", "gpt-4o-mini-tts", "alloy", true, "pcm", 1.2, "Softly");
        StepVerifier.create(model.synthesize("hello"))
                .assertNext(
                        e -> {
                            assertFalse(e.isLast());
                            assertEquals("audio/pcm;rate=24000", e.mediaType());
                            assertEquals("AQ==", ((Base64Source) e.audio().getSource()).getData());
                        })
                .expectNextCount(1)
                .assertNext(
                        e -> {
                            assertTrue(e.isLast());
                            assertNull(e.audio());
                            assertEquals(3L, e.usage().inputTokens());
                            assertEquals(9L, e.usage().outputTokens());
                        })
                .expectComplete()
                .verify(Duration.ofSeconds(15));
        assertEquals("Softly", body.get().get("instructions").asText());
        assertEquals(1.2, body.get().get("speed").asDouble());
        assertEquals("sse", body.get().get("stream_format").asText());
        assertEquals("pcm", body.get().get("response_format").asText());
    }

    @Test
    void binarySpeechPreservesNonUtf8Bytes() throws IOException {
        String url = serve(200, "audio/mpeg", new byte[] {-1, 0, 1});
        var model = new OpenAITTSModel(url, "test", "tts-1-hd", "alloy", false, "mp3", 1, null);
        StepVerifier.create(model.synthesize("hello"))
                .assertNext(
                        e -> {
                            assertTrue(e.isLast());
                            assertEquals("/wAB", ((Base64Source) e.audio().getSource()).getData());
                            assertNull(e.usage());
                        })
                .expectComplete()
                .verify(Duration.ofSeconds(15));
        assertFalse(body.get().has("stream_format"));
        assertEquals("hello", body.get().get("input").asText());
        assertEquals("alloy", body.get().get("voice").asText());
    }

    @Test
    void binaryErrorsAreNotAudio() throws IOException {
        String url = serve(429, "application/json", new byte[] {123, 125});
        var model = new OpenAITTSModel(url, "test", "tts-1", "alloy", true, "mp3", 1, null);
        StepVerifier.create(model.synthesize("hello"))
                .expectErrorMessage("OpenAI speech HTTP 429")
                .verify(Duration.ofSeconds(15));
    }

    @Test
    void binarySpeechRejectsJsonEvenOnSuccessfulHttpStatus() throws IOException {
        String url = serve(200, "application/json", new byte[] {123, 125});
        var model = new OpenAITTSModel(url, "test", "tts-1", "alloy", true, "mp3", 1, null);
        StepVerifier.create(model.synthesize("hello"))
                .expectErrorMessage("Expected audio but received JSON")
                .verify(Duration.ofSeconds(15));
    }

    @Test
    void binarySpeechStreamsAudioBeforeTerminalEvent() throws IOException {
        String url = serve(200, "audio/mpeg", new byte[] {1});
        var model = new OpenAITTSModel(url, "test", "tts-1", "alloy", true, "mp3", 1, null);
        StepVerifier.create(model.synthesize("hello"))
                .assertNext(
                        delta -> {
                            assertFalse(delta.isLast());
                            assertEquals(
                                    "AQ==", ((Base64Source) delta.audio().getSource()).getData());
                        })
                .assertNext(last -> assertTrue(last.isLast()))
                .expectComplete()
                .verify(Duration.ofSeconds(15));
    }

    @Test
    void nullAudioIsNotBase64Data() throws IOException {
        String events =
                """
                data: {"type":"speech.audio.delta","audio":null}

                data: {"type":"speech.audio.done"}

                """;
        String url = serve(200, "text/event-stream", events.getBytes(StandardCharsets.UTF_8));
        var model =
                new OpenAITTSModel(url, "test", "gpt-4o-mini-tts", "alloy", true, "pcm", 1, null);
        StepVerifier.create(model.synthesize("hello"))
                .expectErrorMessage("Invalid OpenAI audio delta")
                .verify(Duration.ofSeconds(15));
    }
}
