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
import io.agentscope.core.model.tts.VoiceCloningClient.Options;
import io.agentscope.core.model.tts.VoiceCloningError;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class VoiceCloningTest {
    @Test
    void requiresConsentAndSendsMultipartBeforeRegistration() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext(
                "/v1/",
                exchange -> {
                    try (exchange) {
                        bodies.add(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.ISO_8859_1));
                        String result =
                                switch (exchange.getRequestURI().getPath()) {
                                    case "/v1/audio/voices" -> "{\"id\":\"voice_1\"}";
                                    case "/v1/files/upload" ->
                                            "{\"base_resp\":{\"status_code\":0},\"file\":{\"file_id\":123}}";
                                    case "/v1/voice_clone" -> "{\"base_resp\":{\"status_code\":0}}";
                                    default -> "{}";
                                };
                        byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var openai = new OpenAIVoiceCloningClient(base, "key");
            var mini = new MiniMaxVoiceCloningClient(base, "key");
            byte[] sample = {1, 2};
            var options = new Options("demo", "wav", null);
            assertThrows(
                    VoiceCloningError.class,
                    () -> openai.createVoice(sample, null, options).block());
            assertEquals(
                    "voice_1",
                    openai.createVoice(sample, null, new Options("demo", "wav", "consent_1"))
                            .block());
            assertTrue(bodies.get(0).contains("consent_1"));
            assertTrue(bodies.get(0).contains("name=\"audio_sample\""));
            String id = mini.createVoice(sample, null, options).block();
            assertTrue(bodies.get(1).contains("voice_clone"));
            assertTrue(bodies.get(2).contains("\"file_id\":123"));
            assertTrue(bodies.get(2).contains(id));
        } finally {
            server.stop(0);
        }
    }
}
