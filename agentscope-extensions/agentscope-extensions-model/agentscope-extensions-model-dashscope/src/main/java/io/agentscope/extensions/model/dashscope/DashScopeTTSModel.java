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
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.tts.TTSModelBase;
import io.agentscope.core.model.tts.TTSUsage;
import io.agentscope.core.util.JsonUtils;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import reactor.core.publisher.Flux;

/** DashScope Qwen TTS. Uses SSE for both modes so batch output contains inline audio. */
public class DashScopeTTSModel extends TTSModelBase {
    private final String model;
    private final String voice;
    private final String apiKey;
    private final String endpoint;
    private final HttpTransport transport;

    /** Configures the Qwen model and voice for a regional DashScope API v1 base URL. */
    public DashScopeTTSModel(
            String baseUrl, String apiKey, String model, String voice, boolean stream) {
        this(baseUrl, apiKey, model, voice, stream, HttpTransportFactory.getDefault());
    }

    /** Uses a caller-managed HTTP transport. */
    public DashScopeTTSModel(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            boolean stream,
            HttpTransport transport) {
        this(
                baseUrl,
                apiKey,
                model,
                voice,
                stream,
                transport,
                "/services/aigc/multimodal-generation/generation",
                "audio/pcm;rate=24000");
    }

    DashScopeTTSModel(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            boolean stream,
            HttpTransport transport,
            String path,
            String mediaType) {
        super(stream, mediaType);
        this.endpoint = Objects.requireNonNull(baseUrl).replaceFirst("/+$", "") + path;
        this.apiKey = Objects.requireNonNull(apiKey);
        this.model = Objects.requireNonNull(model);
        this.voice = Objects.requireNonNull(voice);
        this.transport = Objects.requireNonNull(transport);
    }

    Map<String, Object> input(String text) {
        return Map.of("text", text, "voice", voice);
    }

    @Override
    protected Flux<Frame> frames(String text) {
        HttpRequest request =
                HttpRequest.builder()
                        .url(endpoint)
                        .method("POST")
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .header("X-DashScope-SSE", "enable")
                        .body(
                                JsonUtils.getJsonCodec()
                                        .toJson(Map.of("model", model, "input", input(text))))
                        .build();
        return transport.stream(request).map(DashScopeTTSModel::decode);
    }

    private static Frame decode(String data) {
        JsonNode event = JsonUtils.getJsonCodec().fromJson(data, JsonNode.class);
        JsonNode output = event.path("output");
        if (!output.isObject() || event.hasNonNull("code")) {
            throw new IllegalStateException(
                    "DashScope synthesis failed: " + event.path("code").asText("missing output"));
        }
        String reason = output.path("finish_reason").asText("");
        // CosyVoice sends the literal string "null" for in-progress sentence events.
        if (!reason.isEmpty() && !"null".equals(reason) && !"stop".equals(reason)) {
            throw new IllegalStateException("Unexpected DashScope finish reason: " + reason);
        }
        JsonNode audio = output.path("audio").path("data");
        if (!audio.isMissingNode() && !audio.isNull() && !audio.isTextual()) {
            throw new IllegalStateException("Invalid DashScope audio delta");
        }
        JsonNode usage = event.path("usage");
        TTSUsage counters =
                usage.isObject()
                        ? new TTSUsage(
                                counter(usage, "input_tokens"),
                                counter(usage, "output_tokens"),
                                counter(usage, "characters"))
                        : null;
        return new Frame(
                Base64.getDecoder().decode(audio.asText("")), "stop".equals(reason), counters);
    }

    private static Long counter(JsonNode usage, String key) {
        return usage.path(key).isNumber() ? usage.path(key).longValue() : null;
    }
}
