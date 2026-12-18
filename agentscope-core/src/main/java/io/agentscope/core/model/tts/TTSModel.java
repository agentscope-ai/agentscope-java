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
package io.agentscope.core.model.tts;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Text-to-speech synthesis for a complete text input. */
public interface TTSModel {
    /** Whether synthesis returns incremental audio instead of one complete result. */
    boolean stream();

    /** Whether this provider accepts incremental text input in a live session. */
    default boolean supportsRealtime() {
        return false;
    }

    /** Opens an incremental text session on a realtime model. */
    default Mono<Void> connect() {
        return Mono.error(new UnsupportedOperationException("Realtime synthesis is not supported"));
    }

    /** Supplies more text to an open realtime session. */
    default Mono<Void> push(String text) {
        return Mono.error(new UnsupportedOperationException("Realtime synthesis is not supported"));
    }

    /** Releases an open realtime session. Stateless models have nothing to release. */
    default Mono<Void> close() {
        return Mono.empty();
    }

    /** Starts a fresh request on subscription. A successful request has one final event. */
    Flux<TTSResponse> synthesize(String text);
}
