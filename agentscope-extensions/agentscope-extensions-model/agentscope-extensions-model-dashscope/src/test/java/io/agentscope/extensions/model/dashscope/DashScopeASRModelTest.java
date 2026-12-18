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
package io.agentscope.extensions.model.dashscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.asr.ASRUsage;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.credential.DashScopeCredential;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

class DashScopeASRModelTest {
    @Test
    void qwenCatalogSeparatesBatchAndRealtimeParameters() {
        var cards =
                DashScopeCredential.builder()
                        .apiKey("offline")
                        .build()
                        .listAsrModels()
                        .block(Duration.ofSeconds(5));
        var expected =
                Map.of(
                        "qwen-audio-3.1-asr-flash",
                                Set.of("keep_dialect", "speaker_diarization_enabled"),
                        "qwen-audio-3.1-asr-flash-streaming",
                                Set.of("keep_dialect", "semantic_punctuation_enabled"));
        expected.forEach(
                (name, fields) -> {
                    var card =
                            cards.stream()
                                    .filter(c -> name.equals(c.name()))
                                    .findFirst()
                                    .orElseThrow();
                    var properties = (Map<?, ?>) card.parameterSchema().get("properties");
                    assertEquals(fields, properties.keySet(), name);
                });
    }

    @Test
    void sendsNativeAudioDataAndDecodesTranscript() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setBody(
                                    """
                                    {"output":{"choices":[{"message":{"content":[{"text":"hello"},{"text":" world"}]}}]},
                                     "usage":{"seconds":2,"output_tokens_details":{"text_tokens":3}}}
                                    """));
            var model =
                    new DashScopeASRModel(
                            server.url("/api/v1/").toString(), "key", "qwen3-asr-flash");
            var response =
                    model.transcribe(new byte[] {0, 1, -1}, "voice.WAV")
                            .block(Duration.ofSeconds(5));
            var request = server.takeRequest();
            assertEquals("POST", request.getMethod());
            assertEquals(
                    "/api/v1/services/aigc/multimodal-generation/generation", request.getPath());
            assertEquals("Bearer key", request.getHeader("Authorization"));
            var json =
                    JsonUtils.getJsonCodec().fromJson(request.getBody().readUtf8(), JsonNode.class);
            assertEquals("qwen3-asr-flash", json.path("model").asText());
            assertEquals("user", json.at("/input/messages/0/role").asText());
            assertEquals(
                    "data:audio/wav;base64,AAH/",
                    json.at("/input/messages/0/content/0/audio").asText());
            assertEquals("hello world", response.text());
            assertEquals(new ASRUsage(null, 3L, null, 2.0), response.usage());
        }
    }

    @Test
    void missingTranscriptIsNotSilence() throws IOException {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"output\":{}}"));
            var model =
                    new DashScopeASRModel(
                            server.url("/api/v1").toString(), "key", "qwen-audio-asr");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            model.transcribe(new byte[] {1}, "test.mp3")
                                    .block(Duration.ofSeconds(5)));
        }
    }
}
