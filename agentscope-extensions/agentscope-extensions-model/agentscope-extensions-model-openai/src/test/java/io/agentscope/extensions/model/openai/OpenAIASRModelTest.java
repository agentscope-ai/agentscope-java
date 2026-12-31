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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.model.asr.ASRUsage;
import io.agentscope.core.model.transport.HttpTransportException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OpenAIASRModelTest {
    private HttpServer server;
    private final AtomicReference<String> type = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    private OpenAIASRModel serve(String model, int status, String response) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/audio/transcriptions",
                exchange -> {
                    try (exchange) {
                        type.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                        authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        body.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.ISO_8859_1));
                        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        return new OpenAIASRModel(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", "key", model);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void sendsBinaryMultipartAndReadsUsage() throws IOException {
        var model =
                serve(
                        "gpt-4o-mini-transcribe",
                        200,
                        """
                        {"text":"hello","usage":{"type":"tokens","input_tokens":7,"output_tokens":2,"total_tokens":9}}
                        """);
        byte[] audio = {0, -1, 13, 10, 1};
        var result = model.transcribe(audio, "voice.mp3").block(Duration.ofSeconds(5));
        assertEquals("hello", result.text());
        assertEquals(new ASRUsage(7L, 2L, 9L, null), result.usage());
        assertEquals("Bearer key", authorization.get());
        assertTrue(type.get().startsWith("multipart/form-data; boundary="));
        String boundary = type.get().split("boundary=")[1];
        assertTrue(body.get().startsWith("--" + boundary + "\r\n"));
        assertTrue(body.get().contains("name=\"model\"\r\n\r\ngpt-4o-mini-transcribe\r\n"));
        assertTrue(body.get().contains("name=\"file\"; filename=\"voice.mp3\""));
        assertTrue(
                body.get()
                        .endsWith(
                                "\r\n\r\n"
                                        + new String(audio, StandardCharsets.ISO_8859_1)
                                        + "\r\n--"
                                        + boundary
                                        + "--\r\n"));
    }

    @Test
    void whisperDurationIsNotATokenCount() throws IOException {
        var result =
                serve(
                                "whisper-1",
                                200,
                                "{\"text\":\"\",\"usage\":{\"type\":\"duration\",\"seconds\":1.5}}")
                        .transcribe(new byte[] {1}, "clip.wav")
                        .block(Duration.ofSeconds(5));
        assertEquals(new ASRUsage(null, null, null, 1.5), result.usage());
    }

    @Test
    void preservesHttpStatus() throws IOException {
        var model = serve("gpt-4o-transcribe", 429, "busy");
        var error =
                assertThrows(
                        HttpTransportException.class,
                        () ->
                                model.transcribe(new byte[] {1}, "clip.wav")
                                        .block(Duration.ofSeconds(5)));
        assertEquals(429, error.getStatusCode());
    }

    @Test
    void emptySuccessfulBodyDoesNotCompleteWithoutTranscript() throws IOException {
        var model = serve("gpt-4o-transcribe", 200, "");
        assertThrows(
                IllegalStateException.class,
                () -> model.transcribe(new byte[] {1}, "clip.wav").block(Duration.ofSeconds(5)));
    }
}
