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
package io.agentscope.core.model.asr;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Speech recognition from encoded audio, without a public file URL. */
public interface ASRModel {
    /** Whether the model also accepts incremental audio input. */
    default boolean supportsRealtime() {
        return false;
    }

    /**
     * Transcribes a complete recording on subscription.
     * @param audio encoded audio bytes, kept unchanged until completion
     * @param filename a plain filename including the audio format extension
     * @return one transcript, or an error if input or transcription fails
     */
    Mono<ASRResponse> transcribe(byte[] audio, String filename);

    /** Opens a live recognition session. */
    default Mono<Void> connect() {
        return Mono.error(new UnsupportedOperationException("Batch ASR"));
    }

    /** Sends a chunk of PCM to an open session. */
    default Mono<Void> push(byte[] audio) {
        return Mono.error(new UnsupportedOperationException("Batch ASR"));
    }

    /** Finishes the session, optionally sending one last chunk. Partial results are cumulative. */
    default Flux<ASRResponse> transcribe(byte[] audio) {
        return Flux.error(new UnsupportedOperationException("Batch ASR"));
    }

    /** Releases a live session. */
    default Mono<Void> close() {
        return Mono.empty();
    }
}
