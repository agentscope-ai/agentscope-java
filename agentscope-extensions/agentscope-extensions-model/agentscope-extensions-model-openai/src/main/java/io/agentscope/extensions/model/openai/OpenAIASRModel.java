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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.asr.ASRModelBase;
import io.agentscope.core.model.asr.ASRResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import reactor.core.publisher.Mono;

/** Batch transcription with OpenAI transcription models, including whisper-1. */
public final class OpenAIASRModel extends ASRModelBase {
    /** Uses the public OpenAI endpoint. */
    public OpenAIASRModel(String apiKey, String model) {
        this("https://api.openai.com/v1", apiKey, model);
    }

    /** Uses a versioned OpenAI-compatible base URL. */
    public OpenAIASRModel(String baseUrl, String apiKey, String model) {
        super(baseUrl.replaceFirst("/+$", "") + "/audio/transcriptions", apiKey, model);
    }

    @Override
    protected Mono<ASRResponse> transcribeBatch(byte[] audio, String filename) {
        String boundary = UUID.randomUUID().toString();
        String prefix =
                "--"
                        + boundary
                        + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                        + model
                        + "\r\n--"
                        + boundary
                        + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                        + filename
                        + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
        String suffix = "\r\n--" + boundary + "--\r\n";
        return post(
                        "multipart/form-data; boundary=" + boundary,
                        prefix.getBytes(StandardCharsets.UTF_8),
                        audio,
                        suffix.getBytes(StandardCharsets.UTF_8))
                .map(
                        json -> {
                            JsonNode text = json.path("text");
                            if (!text.isTextual())
                                throw new IllegalStateException("Missing OpenAI transcript");
                            return new ASRResponse(text.textValue(), usage(json.path("usage")));
                        });
    }
}
