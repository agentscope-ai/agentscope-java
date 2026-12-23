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
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.model.transport.WebSocketTransport;
import io.agentscope.core.model.tts.TTSModel;
import io.agentscope.core.model.tts.TTSResponse;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Qwen realtime speech synthesis. Use one adapter per simultaneous conversation. */
public final class DashScopeRealtimeTTSModel implements TTSModel {
    private static final String PCM = "audio/pcm;rate=24000";
    private final SpeechSession<TTSResponse> session;
    private final String voice;

    /** Uses the public China endpoint with a caller-owned transport. */
    public DashScopeRealtimeTTSModel(WebSocketTransport transport, String key, String voice) {
        this(
                transport,
                "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-tts-flash-realtime",
                key,
                voice);
    }

    /** The endpoint includes the model query parameter. */
    public DashScopeRealtimeTTSModel(
            WebSocketTransport transport, String endpoint, String key, String voice) {
        this.voice = voice;
        session = new SpeechSession<>(transport, endpoint, key);
    }

    @Override
    public boolean stream() {
        return true;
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
        return session.connect(new Protocol());
    }

    @Override
    public Mono<Void> push(String text) {
        return session.push(append(text));
    }

    private static Map<String, Object> append(String text) {
        return Map.of(
                "event_id",
                UUID.randomUUID().toString(),
                "type",
                "input_text_buffer.append",
                "text",
                text);
    }

    /** A null input finishes a manual session. A complete string starts a new session. */
    @Override
    public Flux<TTSResponse> synthesize(String text) {
        return text == null ? session.finish(Flux.empty()) : synthesizeStream(Flux.just(text));
    }

    /** Delivers PCM while the source is still producing text. */
    public Flux<TTSResponse> synthesizeStream(Flux<String> text) {
        return connect().thenMany(session.finish(text.map(DashScopeRealtimeTTSModel::append)));
    }

    private final class Protocol implements SpeechSession.Protocol<TTSResponse> {
        public Object start() {
            return Map.of(
                    "event_id",
                    UUID.randomUUID().toString(),
                    "type",
                    "session.update",
                    "session",
                    Map.of(
                            "voice",
                            voice,
                            "mode",
                            "server_commit",
                            "response_format",
                            "pcm",
                            "sample_rate",
                            24000));
        }

        public Object finish() {
            return Map.of("event_id", UUID.randomUUID().toString(), "type", "session.finish");
        }

        public boolean ready(JsonNode e) {
            return "session.updated".equals(e.path("type").asText());
        }

        public boolean last(JsonNode e) {
            return "session.finished".equals(e.path("type").asText());
        }

        public TTSResponse decode(JsonNode e) {
            if (last(e)) return new TTSResponse(null, PCM, true, null);
            if (!"response.audio.delta".equals(e.path("type").asText())) return null;
            String data = e.path("delta").textValue();
            if (data == null || data.isEmpty())
                throw new IllegalStateException("Missing PCM delta");
            return new TTSResponse(
                    DataBlock.builder().source(new Base64Source(PCM, data)).build(),
                    PCM,
                    false,
                    null);
        }
    }
}
