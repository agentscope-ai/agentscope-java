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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.asr.ASRModelBase;
import io.agentscope.core.model.asr.ASRResponse;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import reactor.core.publisher.Mono;

/** Batch recognition using DashScope's native multimodal generation API. */
public final class DashScopeASRModel extends ASRModelBase {
    /** Uses the DashScope China endpoint. */
    public DashScopeASRModel(String apiKey, String model) {
        this("https://dashscope.aliyuncs.com/api/v1", apiKey, model);
    }

    /** Uses a regional base URL including the API version. */
    public DashScopeASRModel(String baseUrl, String apiKey, String model) {
        super(
                baseUrl.replaceFirst("/+$", "") + "/services/aigc/multimodal-generation/generation",
                apiKey,
                model);
    }

    @Override
    protected Mono<ASRResponse> transcribeBatch(byte[] audio, String filename) {
        String format = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String data =
                "data:audio/" + format + ";base64," + Base64.getEncoder().encodeToString(audio);
        var message = Map.of("role", "user", "content", List.of(Map.of("audio", data)));
        var body = Map.of("model", model, "input", Map.of("messages", List.of(message)));
        return post(
                        "application/json",
                        JsonUtils.getJsonCodec().toJson(body).getBytes(StandardCharsets.UTF_8))
                .map(
                        json -> {
                            JsonNode content = json.at("/output/choices/0/message/content");
                            StringBuilder text = new StringBuilder();
                            boolean found = false;
                            for (JsonNode part : content) {
                                if (part.path("text").isTextual()) {
                                    text.append(part.get("text").textValue());
                                    found = true;
                                }
                            }
                            if (!found)
                                throw new IllegalStateException("Missing DashScope transcript");
                            return new ASRResponse(text.toString(), usage(json.path("usage")));
                        });
    }
}
