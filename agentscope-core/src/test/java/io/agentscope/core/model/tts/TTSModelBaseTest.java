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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.model.tts.TTSModelBase.Frame;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class TTSModelBaseTest {
    private static final Frame FIRST = new Frame(new byte[] {1}, false, null);
    private static final Frame LAST = new Frame(new byte[] {2}, true, new TTSUsage(null, null, 2L));

    private TTSModel model(boolean stream, Flux<Frame> source) {
        return new TTSModelBase(stream, "audio/mpeg") {
            @Override
            protected Flux<Frame> frames(String text) {
                return source;
            }
        };
    }

    @Test
    void batchDecodesAudioIndependentlyOnEachSubscription() {
        var result = model(false, Flux.just(FIRST, LAST, FIRST)).synthesize("hi");
        for (int i = 0; i < 2; i++) {
            StepVerifier.create(result)
                    .assertNext(
                            event -> {
                                assertEquals(
                                        "AQI=",
                                        ((Base64Source) event.audio().getSource()).getData());
                                assertTrue(event.isLast());
                                assertEquals(LAST.usage(), event.usage());
                            })
                    .verifyComplete();
        }
    }

    @Test
    void streamsImmediatelyAndCancelsUpstream() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Flux<Frame> source =
                Flux.just(FIRST).concatWith(Flux.never()).doOnCancel(() -> cancelled.set(true));
        StepVerifier.create(model(true, source).synthesize("hi"))
                .assertNext(e -> assertFalse(e.isLast()))
                .thenCancel()
                .verify();
        assertTrue(cancelled.get());
    }

    @Test
    void rejectsTruncatedOrEmptyAudioAndBlankInput() {
        StepVerifier.create(model(false, Flux.just(FIRST)).synthesize("hi"))
                .verifyError(IllegalStateException.class);
        StepVerifier.create(
                        model(true, Flux.just(new Frame(new byte[0], true, null))).synthesize("hi"))
                .verifyError(IllegalStateException.class);
        StepVerifier.create(model(true, Flux.just(LAST)).synthesize(" "))
                .verifyError(IllegalArgumentException.class);
    }

    @Test
    void preservesFailureAfterFirstDelta() {
        var failure = new IllegalStateException("interrupted");
        StepVerifier.create(
                        model(true, Flux.just(FIRST).concatWith(Flux.error(failure)))
                                .synthesize("hi"))
                .expectNextCount(1)
                .expectErrorMatches(error -> error == failure)
                .verify();
    }

    @Test
    void statelessModelsDoNotAdvertiseRealtimeSessions() {
        var model = model(true, Flux.just(LAST));
        assertFalse(model.supportsRealtime());
        StepVerifier.create(model.connect()).verifyError(UnsupportedOperationException.class);
        StepVerifier.create(model.push("hi")).verifyError(UnsupportedOperationException.class);
        StepVerifier.create(model.close()).verifyComplete();
    }

    @Test
    void preservesLatestCumulativeUsageWhenFinalFrameOmitsIt() {
        var usage = new TTSUsage(null, null, 5L);
        var source =
                Flux.just(
                        FIRST,
                        new Frame(new byte[0], false, LAST.usage()),
                        new Frame(new byte[0], false, usage),
                        new Frame(new byte[0], true, null));
        for (boolean stream : new boolean[] {true, false}) {
            StepVerifier.create(model(stream, source).synthesize("hello"))
                    .expectNextCount(stream ? 1 : 0)
                    .assertNext(
                            last -> {
                                assertTrue(last.isLast());
                                assertEquals(usage, last.usage());
                            })
                    .verifyComplete();
        }
    }
}
