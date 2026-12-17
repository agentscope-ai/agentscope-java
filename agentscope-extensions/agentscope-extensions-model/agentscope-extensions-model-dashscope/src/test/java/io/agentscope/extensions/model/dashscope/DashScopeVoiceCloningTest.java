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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.tts.VoiceCloningClient.Options;
import io.agentscope.core.model.tts.VoiceCloningError;
import io.agentscope.extensions.model.dashscope.credential.DashScopeCredential;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

class DashScopeVoiceCloningTest {
    @Test
    void catalogAndVoiceSchema() {
        var credential = DashScopeCredential.builder().apiKey("key").build();
        var tts = credential.listTtsModels().block();
        assertEquals(10, tts.size());
        var asr = credential.listAsrModels().block();
        assertEquals(3, asr.size());
        assertTrue(asr.stream().anyMatch(card -> card.realtime()));
        var card = tts.stream().filter(c -> c.realtime()).findFirst().orElseThrow();
        assertEquals("Cherry", card.voices().get(0));
        assertTrue(card.parameterSchema().toString().contains("enum=[Cherry"));
    }

    @Test
    void differentEnrollmentProtocols() throws Exception {
        try (var server = new MockWebServer()) {
            var options = new Options("demo", "wav", null);
            var base = server.url("/api/v1").toString();
            var qwen = new DashScopeVoiceCloningClient(base, "key", "qwen3-tts-vc");
            var cosy = new DashScopeVoiceCloningClient(base, "key", "cosyvoice-v3-plus");
            server.enqueue(new MockResponse().setBody("{\"output\":{\"voice\":\"v1\"}}"));
            server.enqueue(new MockResponse().setBody("{\"output\":{\"voice_id\":\"v2\"}}"));
            assertEquals("v1", qwen.createVoice(new byte[] {1}, null, options).block());
            var first = server.takeRequest();
            assertEquals("/api/v1/services/audio/tts/customization", first.getPath());
            assertTrue(first.getBody().readUtf8().contains("data:audio/wav;base64,AQ=="));
            assertEquals(
                    "v2", cosy.createVoice(null, "https://example.org/demo.wav", options).block());
            assertTrue(server.takeRequest().getBody().readUtf8().contains("create_voice"));
            assertThrows(
                    VoiceCloningError.class, () -> qwen.createVoice(null, null, options).block());
            assertThrows(
                    VoiceCloningError.class,
                    () ->
                            cosy.createVoice(
                                            new byte[] {1}, "https://example.org/demo.wav", options)
                                    .block());
        }
    }
}
