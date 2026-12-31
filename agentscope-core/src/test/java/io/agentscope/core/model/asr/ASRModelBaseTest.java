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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ASRModelBaseTest {
    private final AtomicInteger calls = new AtomicInteger();
    private final ASRModel model =
            new ASRModelBase("unused", "key", "test") {
                @Override
                protected Mono<ASRResponse> transcribeBatch(byte[] audio, String filename) {
                    calls.incrementAndGet();
                    return Mono.just(new ASRResponse("", null));
                }
            };

    @Test
    void eachSubscriptionStartsOneBatch() {
        assertFalse(model.supportsRealtime());
        Mono<ASRResponse> result = model.transcribe(new byte[] {1}, "clip.wav");
        assertEquals(0, calls.get());
        assertEquals("", result.block().text());
        assertNull(result.block().usage());
        assertEquals(2, calls.get());
    }

    @Test
    void invalidInputsFailBeforeProviderCall() {
        for (String filename :
                new String[] {
                    null, "", "audio", ".mp3", "dir/a.wav", "a\\b.wav", "a\"\r\nX: injected.wav"
                }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> model.transcribe(new byte[] {1}, filename).block());
        }
        assertThrows(IllegalArgumentException.class, () -> model.transcribe(null, "a.wav").block());
        assertThrows(
                IllegalArgumentException.class,
                () -> model.transcribe(new byte[0], "a.wav").block());
        assertEquals(0, calls.get());
    }
}
