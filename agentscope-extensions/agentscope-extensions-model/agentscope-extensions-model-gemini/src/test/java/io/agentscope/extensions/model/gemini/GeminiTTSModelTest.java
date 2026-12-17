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
package io.agentscope.extensions.model.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.Client;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Base64Source;
import io.agentscope.extensions.model.gemini.credential.GeminiCredential;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;

class GeminiTTSModelTest {
    @Test
    void sendsSpeechToRequestedApiVersion() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var paths = new ConcurrentLinkedQueue<String>();
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        paths.add(exchange.getRequestURI().getPath());
                        exchange.getRequestBody().readAllBytes();
                        var audio =
                                """
                                {"candidates":[{"content":{"role":"model","parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"AQI="}}]}}]}
                                """
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, audio.length);
                        exchange.getResponseBody().write(audio);
                    }
                });
        server.start();
        try {
            String name = "gemini-2.5-flash-preview-tts";
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String version : new String[] {null, "v1"}) {
                var options = HttpOptions.builder().baseUrl(baseUrl);
                if (version != null) options.apiVersion(version);
                try (var client =
                        Client.builder()
                                .apiKey("offline")
                                .vertexAI(false)
                                .httpOptions(options.build())
                                .build()) {
                    new GeminiTTSModel(client, name, "Kore", null)
                            .synthesize("hello")
                            .blockLast(Duration.ofSeconds(8));
                }
            }
            String suffix = "/models/" + name + ":generateContent";
            String env = System.getenv("GOOGLE_GENAI_API_VERSION");
            assertEquals(
                    "/"
                            + (env == null || env.isBlank() || "beta".equals(env) ? "v1beta" : env)
                            + suffix,
                    paths.remove());
            assertEquals("/v1" + suffix, paths.remove());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuresStyleAndWrapsPcmOnce() {
        var model =
                new GeminiTTSModel(
                        (name, content, config) -> {
                            assertEquals(
                                    "Kore",
                                    config.speechConfig()
                                            .get()
                                            .voiceConfig()
                                            .get()
                                            .prebuiltVoiceConfig()
                                            .get()
                                            .voiceName()
                                            .get());
                            assertEquals(
                                    "cheerful",
                                    content.parts()
                                            .get()
                                            .get(0)
                                            .speechMetadata()
                                            .get()
                                            .style()
                                            .get());
                            return CompletableFuture.completedFuture(
                                    GenerateContentResponse.fromJson(
                                            """
                                            {"candidates":[{"content":{"role":"model","parts":[
                                            {"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"AQI="}},
                                            {"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"AwQ="}}]}}]}
                                            """));
                        },
                        "gemini-3.8-flash-tts",
                        "Kore",
                        "cheerful");
        var response = model.synthesize("hello").single().block();
        assertEquals("audio/wav", response.mediaType());
        var bytes =
                Base64.getDecoder().decode(((Base64Source) response.audio().getSource()).getData());
        var wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(48, bytes.length);
        assertEquals(24000, wav.getInt(24));
        assertEquals(4, wav.getInt(40));
        assertEquals(0x04030201, wav.getInt(44));
    }

    @Test
    void discoversGeminiPresets() {
        var credential = GeminiCredential.builder().apiKey("offline").build();
        var cards = credential.listTtsModels().block();
        assertEquals(4, cards.size());
        for (var card : cards) {
            var properties = (Map<?, ?>) card.parameterSchema().get("properties");
            assertEquals(
                    card.name().startsWith("gemini-3.8-"),
                    properties.containsKey("style"),
                    card.name());
        }
        assertTrue(credential.listAsrModels().block().isEmpty());
    }
}
