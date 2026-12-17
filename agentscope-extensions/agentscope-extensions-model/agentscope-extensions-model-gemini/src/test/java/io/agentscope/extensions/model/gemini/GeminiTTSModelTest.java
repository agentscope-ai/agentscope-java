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

import com.google.genai.types.GenerateContentResponse;
import io.agentscope.core.message.Base64Source;
import io.agentscope.extensions.model.gemini.credential.GeminiCredential;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class GeminiTTSModelTest {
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
        assertEquals(4, credential.listTtsModels().block().size());
        assertTrue(credential.listAsrModels().block().isEmpty());
    }
}
