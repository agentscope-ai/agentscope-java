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

import io.agentscope.core.model.tts.VoiceCloningClientBase;
import io.agentscope.core.model.tts.VoiceCloningError;
import java.util.Map;
import reactor.core.publisher.Mono;

/** Enrolls a sample using an existing OpenAI voice consent ID. */
public final class OpenAIVoiceCloningClient extends VoiceCloningClientBase {
    public OpenAIVoiceCloningClient(String apiKey) {
        this("https://api.openai.com/v1", apiKey);
    }

    public OpenAIVoiceCloningClient(String baseUrl, String apiKey) {
        super(baseUrl, apiKey);
    }

    @Override
    protected Mono<String> enroll(byte[] audio, String url, Options options) {
        if (audio == null || options.consentId() == null || options.consentId().isBlank())
            throw new VoiceCloningError("OpenAI needs audio bytes and a consent ID");
        return upload(
                        "/audio/voices",
                        Map.of("name", options.name(), "consent", options.consentId()),
                        "audio_sample",
                        audio,
                        options)
                .map(result -> result.path("id").asText(""));
    }
}
