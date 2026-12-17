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
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.tts.TTSModelBase;
import io.agentscope.core.model.tts.TTSUsage;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** OpenAI speech synthesis. GPT speech models use SSE and the TTS-1 family returns binary audio. */
public final class OpenAITTSModel extends TTSModelBase {
    private final String endpoint;
    private final String apiKey;
    private final String model;
    private final String voice;
    private final String format;
    private final double speed;
    private final String instructions;

    /** Uses the public OpenAI endpoint with MP3 output at normal speed. */
    public OpenAITTSModel(String apiKey, String model, String voice, boolean stream) {
        this("https://api.openai.com/v1", apiKey, model, voice, stream, "mp3", 1.0, null);
    }

    /** Configures a speech endpoint under a versioned base URL and optional voice instructions. */
    public OpenAITTSModel(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            boolean stream,
            String format,
            double speed,
            String instructions) {
        super(
                stream,
                switch (format) {
                    case "mp3" -> "audio/mpeg";
                    case "pcm" -> "audio/pcm;rate=24000";
                    case "opus" -> "audio/ogg;codecs=opus";
                    case "aac", "flac", "wav" -> "audio/" + format;
                    default ->
                            throw new IllegalArgumentException(
                                    "Unsupported speech format: " + format);
                });
        if (!Double.isFinite(speed) || speed < 0.25 || speed > 4.0) {
            throw new IllegalArgumentException("Speech speed must be between 0.25 and 4.0");
        }
        this.endpoint = Objects.requireNonNull(baseUrl).replaceFirst("/+$", "") + "/audio/speech";
        this.apiKey = Objects.requireNonNull(apiKey);
        this.model = Objects.requireNonNull(model);
        this.voice = Objects.requireNonNull(voice);
        this.format = format;
        this.speed = speed;
        this.instructions = instructions;
        if (binary() && instructions != null) {
            throw new IllegalArgumentException("TTS-1 models do not support instructions");
        }
    }

    private boolean binary() {
        return model.equals("tts-1") || model.equals("tts-1-hd");
    }

    @Override
    protected Flux<Frame> frames(String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", text);
        body.put("voice", voice.startsWith("voice_") ? Map.of("id", voice) : voice);
        body.put("response_format", format);
        body.put("speed", speed);
        if (instructions != null) body.put("instructions", instructions);
        if (binary()) return binaryAudio(JsonUtils.getJsonCodec().toJson(body));
        body.put("stream_format", "sse");
        HttpRequest request =
                HttpRequest.builder()
                        .url(endpoint)
                        .method("POST")
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .body(JsonUtils.getJsonCodec().toJson(body))
                        .build();
        return HttpTransportFactory.getDefault().stream(request).map(OpenAITTSModel::decode);
    }

    private static Frame decode(String data) {
        JsonNode event = JsonUtils.getJsonCodec().fromJson(data, JsonNode.class);
        return switch (event.path("type").asText()) {
            case "speech.audio.delta" -> {
                String audio = event.path("audio").textValue();
                if (audio == null || audio.isBlank()) {
                    throw new IllegalStateException("Invalid OpenAI audio delta");
                }
                yield new Frame(Base64.getDecoder().decode(audio), false, null);
            }
            case "speech.audio.done" -> {
                JsonNode usage = event.path("usage");
                yield new Frame(
                        new byte[0],
                        true,
                        usage.isObject()
                                ? new TTSUsage(
                                        usage.hasNonNull("input_tokens")
                                                ? usage.get("input_tokens").longValue()
                                                : null,
                                        usage.hasNonNull("output_tokens")
                                                ? usage.get("output_tokens").longValue()
                                                : null,
                                        null)
                                : null);
            }
            default ->
                    throw new IllegalStateException(
                            "Unexpected OpenAI speech event: " + event.path("type").asText());
        };
    }

    private Flux<Frame> binaryAudio(String body) {
        // The shared HttpTransport.stream contract decodes SSE lines, which cannot carry raw bytes.
        return HttpClient.create()
                .responseTimeout(Duration.ofSeconds(60))
                .headers(
                        headers ->
                                headers.set("Authorization", "Bearer " + apiKey)
                                        .set("Content-Type", "application/json"))
                .post()
                .uri(endpoint)
                .send((request, out) -> out.sendString(Mono.just(body)))
                .response(
                        (response, content) -> {
                            if (response.status().code() != 200) {
                                return Flux.<Frame>error(
                                        new IllegalStateException(
                                                "OpenAI speech HTTP " + response.status().code()));
                            }
                            String type = response.responseHeaders().get("Content-Type");
                            if (type != null
                                    && type.toLowerCase(java.util.Locale.ROOT).contains("json")) {
                                return Flux.<Frame>error(
                                        new IllegalStateException(
                                                "Expected audio but received JSON"));
                            }
                            return content.asByteArray()
                                    .map(bytes -> new Frame(bytes, false, null));
                        })
                .concatWithValues(new Frame(new byte[0], true, null));
    }
}
