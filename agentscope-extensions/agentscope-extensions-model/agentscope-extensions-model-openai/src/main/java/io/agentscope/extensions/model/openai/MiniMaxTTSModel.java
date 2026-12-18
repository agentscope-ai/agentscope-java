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
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.tts.TTSModelBase;
import io.agentscope.core.util.JsonUtils;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** MiniMax T2A v2 batch and streaming MP3 synthesis for speech-01, 02, 2.6 and 2.8. */
public final class MiniMaxTTSModel extends TTSModelBase {
    private final HttpTransport transport;
    private final String endpoint;
    private final String key;
    private final String model;
    private final String voice;

    /** Uses the international MiniMax endpoint. */
    public MiniMaxTTSModel(String key, String model, String voice, boolean stream) {
        this(
                HttpTransportFactory.getDefault(),
                "https://api.minimax.io/v1",
                key,
                model,
                voice,
                stream);
    }

    /** Accepts a caller-owned transport and regional base URL ending in /v1. */
    public MiniMaxTTSModel(
            HttpTransport transport,
            String baseUrl,
            String key,
            String model,
            String voice,
            boolean stream) {
        super(stream, "audio/mpeg");
        this.transport = transport;
        endpoint = baseUrl.replaceFirst("/+$", "") + "/t2a_v2";
        this.key = key;
        this.model = model;
        this.voice = voice;
    }

    @Override
    protected Flux<Frame> frames(String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("text", text);
        body.put("stream", stream());
        body.put("voice_setting", Map.of("voice_id", voice));
        body.put("audio_setting", Map.of("format", "mp3", "sample_rate", 32000));
        if (stream()) body.put("stream_options", Map.of("exclude_aggregated_audio", true));
        var request =
                HttpRequest.builder()
                        .url(endpoint)
                        .method("POST")
                        .header("Authorization", "Bearer " + key)
                        .header("Content-Type", "application/json")
                        .body(JsonUtils.getJsonCodec().toJson(body))
                        .build();
        Flux<String> packets =
                stream()
                        ? transport.stream(request)
                        : Mono.fromCallable(
                                        () -> {
                                            var response = transport.execute(request);
                                            if (!response.isSuccessful())
                                                throw new IllegalStateException(
                                                        "MiniMax HTTP " + response.getStatusCode());
                                            return response.getBody();
                                        })
                                .subscribeOn(Schedulers.boundedElastic())
                                .flux();
        ByteArrayOutputStream emitted = new ByteArrayOutputStream();
        return packets.map(
                raw -> {
                    JsonNode packet = JsonUtils.getJsonCodec().fromJson(raw, JsonNode.class);
                    if (packet.at("/base_resp/status_code").asInt() != 0)
                        throw new IllegalStateException("MiniMax speech request failed");
                    JsonNode data = packet.path("data");
                    boolean last = !stream() || data.path("status").asInt() == 2;
                    byte[] bytes = HexFormat.of().parseHex(data.path("audio").asText(""));
                    if (!last) emitted.writeBytes(bytes);
                    else if (bytes.length > 0 && emitted.size() > 0) {
                        byte[] prefix = emitted.toByteArray();
                        if (bytes.length < prefix.length
                                || !Arrays.equals(
                                        prefix, 0, prefix.length, bytes, 0, prefix.length))
                            throw new IllegalStateException("Inconsistent MiniMax terminal audio");
                        bytes = Arrays.copyOfRange(bytes, prefix.length, bytes.length);
                    }
                    return new Frame(bytes, last, null);
                });
    }
}
