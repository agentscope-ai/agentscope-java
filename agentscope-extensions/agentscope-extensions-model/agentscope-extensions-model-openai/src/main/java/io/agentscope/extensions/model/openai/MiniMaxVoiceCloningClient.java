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
import io.agentscope.core.model.tts.VoiceCloningClientBase;
import io.agentscope.core.model.tts.VoiceCloningError;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Mono;

/** Uploads a reference recording and registers the resulting MiniMax voice. */
public final class MiniMaxVoiceCloningClient extends VoiceCloningClientBase {
    public MiniMaxVoiceCloningClient(String apiKey) {
        this("https://api.minimax.io/v1", apiKey);
    }

    public MiniMaxVoiceCloningClient(String baseUrl, String apiKey) {
        super(baseUrl, apiKey);
    }

    private static void check(JsonNode result) {
        if (result.at("/base_resp/status_code").asInt(-1) != 0)
            throw new VoiceCloningError("MiniMax rejected enrollment");
    }

    @Override
    protected Mono<String> enroll(byte[] audio, String url, Options options) {
        if (audio == null) throw new VoiceCloningError("MiniMax needs audio bytes");
        String id = options.name() + "_" + UUID.randomUUID().toString().replace("-", "");
        return upload("/files/upload", Map.of("purpose", "voice_clone"), "file", audio, options)
                .flatMap(
                        result -> {
                            check(result);
                            String file = result.at("/file/file_id").asText();
                            if (!file.matches("[1-9][0-9]*"))
                                throw new VoiceCloningError("Invalid MiniMax file ID");
                            return json(
                                    "/voice_clone",
                                    Map.of("file_id", Long.parseLong(file), "voice_id", id));
                        })
                .map(
                        result -> {
                            check(result);
                            return id;
                        });
    }
}
