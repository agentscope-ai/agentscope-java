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
import io.agentscope.core.model.asr.ASRModel;
import io.agentscope.core.model.asr.ASRResponse;
import io.agentscope.core.model.asr.ASRUsage;
import io.agentscope.core.model.transport.WebSocketTransport;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** DashScope streaming recognition of mono signed 16-bit little-endian PCM. */
public final class DashScopeRealtimeASRModel implements ASRModel {
    private final SpeechSession<ASRResponse> session;
    private final int sampleRate;

    /** Uses the public China inference endpoint and 16 kHz audio. */
    public DashScopeRealtimeASRModel(WebSocketTransport transport, String key) {
        this(transport, "wss://dashscope.aliyuncs.com/api-ws/v1/inference", key, 16000);
    }

    /** Configures a regional inference endpoint and the input sample rate in Hz. */
    public DashScopeRealtimeASRModel(
            WebSocketTransport transport, String endpoint, String key, int sampleRate) {
        if (sampleRate <= 0) throw new IllegalArgumentException("Expected positive sample rate");
        this.sampleRate = sampleRate;
        session = new SpeechSession<>(transport, endpoint, key);
    }

    @Override
    public boolean supportsRealtime() {
        return true;
    }

    @Override
    public Mono<Void> close() {
        return session.close();
    }

    @Override
    public Mono<Void> connect() {
        return Mono.defer(() -> session.connect(new Protocol()));
    }

    @Override
    public Mono<Void> push(byte[] audio) {
        return session.push(audio);
    }

    @Override
    public Flux<ASRResponse> transcribe(byte[] audio) {
        return session.finish(Mono.justOrEmpty(audio).flux());
    }

    @Override
    public Mono<ASRResponse> transcribe(byte[] audio, String filename) {
        if (filename == null || !filename.toLowerCase(java.util.Locale.ROOT).endsWith(".pcm"))
            return Mono.error(new IllegalArgumentException("Streaming recognition requires PCM"));
        return transcribeStream(Flux.just(audio)).last();
    }

    /** Emits cumulative revisions and one final transcript when the audio source completes. */
    public Flux<ASRResponse> transcribeStream(Flux<byte[]> audio) {
        return connect().thenMany(session.finish(audio));
    }

    private final class Protocol implements SpeechSession.Protocol<ASRResponse> {
        private final String id = UUID.randomUUID().toString().replace("-", "");
        private final StringBuilder committed = new StringBuilder();
        private String partial = "";

        private Object header(String action) {
            return Map.of("action", action, "task_id", id, "streaming", "duplex");
        }

        public Object start() {
            return Map.of(
                    "header",
                    header("run-task"),
                    "payload",
                    Map.of(
                            "task_group",
                            "audio",
                            "task",
                            "asr",
                            "function",
                            "recognition",
                            "model",
                            "qwen-audio-3.1-asr-flash-streaming",
                            "parameters",
                            Map.of("format", "pcm", "sample_rate", sampleRate),
                            "input",
                            Map.of()));
        }

        public Object finish() {
            return Map.of("header", header("finish-task"), "payload", Map.of("input", Map.of()));
        }

        public boolean ready(JsonNode e) {
            return "task-started".equals(e.at("/header/event").asText());
        }

        public boolean last(JsonNode e) {
            return "task-finished".equals(e.at("/header/event").asText());
        }

        public ASRResponse decode(JsonNode e) {
            if (last(e)) {
                JsonNode duration = e.at("/payload/usage/duration");
                return new ASRResponse(
                        committed.toString() + partial,
                        duration.isNumber()
                                ? new ASRUsage(null, null, null, duration.doubleValue())
                                : null);
            }
            JsonNode sentence = e.at("/payload/output/sentence");
            if (!sentence.path("text").isTextual() || sentence.path("heartbeat").asBoolean())
                return null;
            partial = sentence.get("text").textValue();
            if (sentence.path("sentence_end").asBoolean() || sentence.hasNonNull("end_time")) {
                committed.append(partial);
                partial = "";
            }
            return new ASRResponse(committed.toString() + partial, null, false);
        }
    }
}
