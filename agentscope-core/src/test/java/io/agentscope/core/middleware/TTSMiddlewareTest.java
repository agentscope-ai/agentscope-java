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
package io.agentscope.core.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.ExecutionIdentity;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.DataBlockDeltaEvent;
import io.agentscope.core.event.DataBlockEndEvent;
import io.agentscope.core.event.DataBlockStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.model.tts.TTSModel;
import io.agentscope.core.model.tts.TTSResponse;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class TTSMiddlewareTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final AgentInput INPUT = new AgentInput(List.of());

    private static TTSResponse audio(String data, boolean last) {
        var block = DataBlock.builder().source(new Base64Source("audio/pcm", data)).build();
        return new TTSResponse(block, "audio/pcm", last, null);
    }

    private static TTSModel model(Function<String, Flux<TTSResponse>> fn) {
        return new TTSModel() {
            @Override
            public boolean stream() {
                return true;
            }

            @Override
            public Flux<TTSResponse> synthesize(String text) {
                return fn.apply(text);
            }
        };
    }

    private static Flux<AgentEvent> speak(TTSModel model, Flux<AgentEvent> events) {
        return new TTSMiddleware(model)
                .onAgent(null, RuntimeContext.empty(), INPUT, ignored -> events);
    }

    @Test
    void streamsBeforeReplyEndsAndDoesNotHoldTextBehindAudio() {
        var input = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        var output = Sinks.many().unicast().<TTSResponse>onBackpressureBuffer();
        var identity = new ExecutionIdentity("a", "s", "t", null, "run");
        var first =
                new TextBlockDeltaEvent("r", "b", "Hel")
                        .withExecution(identity)
                        .withSource("agent");
        var second = new TextBlockDeltaEvent("r", "b", "lo!");
        var end = new TextBlockEndEvent("r", "b");
        var result = new AgentResultEvent(null);
        var done = new AgentEndEvent("r");
        var id = new AtomicReference<String>();
        var tts =
                model(
                        text -> {
                            assertEquals("Hello!", text);
                            return output.asFlux();
                        });
        StepVerifier.create(speak(tts, input.asFlux()))
                .then(() -> input.tryEmitNext(first))
                .expectNext(first)
                .then(() -> input.tryEmitNext(second))
                .expectNext(second)
                .then(() -> output.tryEmitNext(audio("YQ==", false)))
                .assertNext(
                        event -> {
                            var start = assertInstanceOf(DataBlockStartEvent.class, event);
                            assertEquals("r", start.getReplyId());
                            assertEquals("audio/pcm", start.getMediaType());
                            assertEquals("b", event.getMetadata().get("textBlockId"));
                            assertSame(identity, event.getExecution());
                            assertEquals("agent", event.getSource());
                            id.set(start.getBlockId());
                        })
                .assertNext(
                        event -> {
                            var delta = assertInstanceOf(DataBlockDeltaEvent.class, event);
                            assertEquals(id.get(), delta.getBlockId());
                            assertEquals("YQ==", delta.getDelta());
                        })
                .then(() -> input.tryEmitNext(end))
                .expectNext(end)
                .then(
                        () -> {
                            input.tryEmitNext(result);
                            input.tryEmitNext(done);
                            input.tryEmitComplete();
                            output.tryEmitNext(audio("Yg==", false));
                            output.tryEmitNext(new TTSResponse(null, "audio/pcm", true, null));
                            output.tryEmitComplete();
                        })
                .assertNext(event -> assertEquals("Yg==", ((DataBlockDeltaEvent) event).getDelta()))
                .assertNext(
                        event -> assertEquals(id.get(), ((DataBlockEndEvent) event).getBlockId()))
                .expectNext(result, done)
                .expectComplete()
                .verify(TIMEOUT);
    }

    @Test
    void separatesInterleavedBlocksAndFlushesUnterminatedTextPerSubscription() {
        List<String> spoken = new ArrayList<>();
        var tts =
                model(
                        text -> {
                            spoken.add(text);
                            return Flux.just(audio("YQ==", true));
                        });
        var events =
                speak(
                        tts,
                        Flux.just(
                                new TextBlockDeltaEvent("r", "a", "first"),
                                new TextBlockDeltaEvent("r", "b", "second\u3002next"),
                                new TextBlockEndEvent("r", "a"),
                                new TextBlockEndEvent("r", "b"),
                                new TextBlockDeltaEvent("other", "a", "tail")));
        StepVerifier.create(
                        events.repeat(1)
                                .ofType(DataBlockStartEvent.class)
                                .map(
                                        event ->
                                                event.getReplyId()
                                                        + event.getMetadata().get("textBlockId")))
                .expectNext("rb", "ra", "rb", "othera", "rb", "ra", "rb", "othera")
                .expectComplete()
                .verify(TIMEOUT);
        assertEquals(
                List.of(
                        "second\u3002",
                        "first",
                        "next",
                        "tail",
                        "second\u3002",
                        "first",
                        "next",
                        "tail"),
                spoken);
    }

    @Test
    void closesPartialAudioAndReportsOnlyIdentifiersThenContinues() {
        var text = new TextBlockDeltaEvent("r", "b", "private! Again.");
        var tts =
                model(
                        sentence ->
                                sentence.startsWith("private")
                                        ? Flux.concat(
                                                Flux.just(audio("YQ==", false)),
                                                Flux.error(new IllegalStateException("secret")))
                                        : Flux.just(audio("Yg==", true)));
        StepVerifier.create(speak(tts, Flux.just(text)))
                .expectNext(text)
                .expectNextCount(2)
                .expectNextMatches(DataBlockEndEvent.class::isInstance)
                .assertNext(
                        event -> {
                            var failure = assertInstanceOf(TTSSynthesisFailedEvent.class, event);
                            assertEquals("tts.failed", failure.getName());
                            assertEquals("b", failure.getValue().get("textBlockId"));
                            String json = JsonUtils.getJsonCodec().toJson(event);
                            assertFalse(json.contains("private"));
                            assertFalse(json.contains("secret"));
                            assertTrue(json.contains("CUSTOM"));
                        })
                .expectNextCount(3)
                .expectComplete()
                .verify(TIMEOUT);
    }

    @Test
    void upstreamErrorCancelsSpeechAndRetainsOriginalCause() {
        var failure = new IllegalStateException("model failed");
        var cancelled = new AtomicBoolean();
        var text = new TextBlockDeltaEvent("r", "b", "Hello!");
        var source = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        var tts =
                model(sentence -> Flux.<TTSResponse>never().doOnCancel(() -> cancelled.set(true)));
        StepVerifier.create(speak(tts, source.asFlux()))
                .then(() -> source.tryEmitNext(text))
                .expectNext(text)
                .then(() -> source.tryEmitError(failure))
                .expectErrorMatches(error -> error == failure)
                .verify(TIMEOUT);
        assertTrue(cancelled.get());
    }

    @Test
    void cancellationClosesLiveSessionAndCancelsBothStreams() {
        List<String> calls = new ArrayList<>();
        var tts =
                new TTSModel() {
                    @Override
                    public boolean stream() {
                        return true;
                    }

                    @Override
                    public boolean supportsRealtime() {
                        return true;
                    }

                    @Override
                    public Mono<Void> connect() {
                        return Mono.fromRunnable(() -> calls.add("open"));
                    }

                    @Override
                    public Mono<Void> push(String text) {
                        return Mono.fromRunnable(() -> calls.add(text));
                    }

                    @Override
                    public Flux<TTSResponse> synthesize(String text) {
                        assertNull(text);
                        return Flux.just(audio("YQ==", false))
                                .concatWith(Flux.never())
                                .doOnCancel(() -> calls.add("cancel"));
                    }

                    @Override
                    public Mono<Void> close() {
                        return Mono.fromRunnable(() -> calls.add("close"));
                    }
                };
        var source =
                Flux.<AgentEvent>just(new TextBlockDeltaEvent("r", "b", "Hi!"))
                        .concatWith(Flux.never())
                        .doOnCancel(() -> calls.add("source"));
        StepVerifier.create(speak(tts, source)).expectNextCount(3).thenCancel().verify(TIMEOUT);
        assertEquals(List.of("open", "Hi!"), calls.subList(0, 2));
        assertTrue(calls.containsAll(List.of("source", "cancel", "close")));
        assertEquals(5, calls.size());
    }

    @Test
    void outerMiddlewareObservesAudioWithoutResubscribingToInnerChain() {
        List<String> calls = new ArrayList<>();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        calls.add("outer");
                        return next.apply(input)
                                .doOnNext(event -> calls.add(event.getType().name()));
                    }
                };
        var speech = new TTSMiddleware(model(text -> Flux.just(audio("YQ==", true))));
        var chain =
                MiddlewareChain.build(
                        List.of(observer, speech),
                        null,
                        RuntimeContext.empty(),
                        MiddlewareBase::onAgent,
                        input ->
                                Flux.defer(
                                        () -> {
                                            calls.add("core");
                                            return Flux.just(
                                                    new TextBlockDeltaEvent("r", "a", "OK."));
                                        }));
        StepVerifier.create(chain.apply(INPUT)).expectNextCount(4).expectComplete().verify(TIMEOUT);
        assertEquals(
                List.of(
                        "outer",
                        "core",
                        "TEXT_BLOCK_DELTA",
                        "DATA_BLOCK_START",
                        "DATA_BLOCK_DELTA",
                        "DATA_BLOCK_END"),
                calls);
    }

    @Test
    void synchronousProviderFailureDoesNotExposeDetailsOrStartAnAudioBlock() {
        var text = new TextBlockDeltaEvent("r", "b", "private.");
        var end = new AgentEndEvent("r");
        TTSModel tts =
                model(
                        ignored -> {
                            throw new IllegalStateException("sensitive");
                        });
        StepVerifier.create(speak(tts, Flux.just(text, end)))
                .expectNext(text)
                .expectNextMatches(TTSSynthesisFailedEvent.class::isInstance)
                .expectNext(end)
                .expectComplete()
                .verify(TIMEOUT);
    }

    @Test
    void batchSpeechBoundsLongSegmentsWithoutSplittingSurrogatePairs() {
        List<String> spoken = new ArrayList<>();
        TTSModel batch =
                new TTSModel() {
                    @Override
                    public boolean stream() {
                        return false;
                    }

                    @Override
                    public Flux<TTSResponse> synthesize(String text) {
                        spoken.add(text);
                        return Flux.just(audio("YQ==", true));
                    }
                };
        String first = "x".repeat(255) + "\uD83D\uDE00";
        StepVerifier.create(
                        speak(
                                        batch,
                                        Flux.just(
                                                new TextBlockDeltaEvent("r", "b", first + "tail"),
                                                new TextBlockEndEvent("r", "b")))
                                .ofType(DataBlockEndEvent.class))
                .expectNextCount(2)
                .expectComplete()
                .verify(TIMEOUT);
        assertEquals(List.of(first, "tail"), spoken);
    }

    @Test
    void rejectedConnectionDoesNotCloseAnotherSession() {
        var closed = new AtomicBoolean();
        var tts =
                new TTSModel() {
                    @Override
                    public boolean stream() {
                        return true;
                    }

                    @Override
                    public boolean supportsRealtime() {
                        return true;
                    }

                    @Override
                    public Mono<Void> connect() {
                        return Mono.error(new IllegalStateException("already connected"));
                    }

                    @Override
                    public Mono<Void> close() {
                        return Mono.fromRunnable(() -> closed.set(true));
                    }

                    @Override
                    public Flux<TTSResponse> synthesize(String text) {
                        throw new AssertionError();
                    }
                };
        var text = new TextBlockDeltaEvent("r", "b", "Hello!");
        StepVerifier.create(speak(tts, Flux.just(text)))
                .expectNext(text)
                .expectNextMatches(TTSSynthesisFailedEvent.class::isInstance)
                .expectComplete()
                .verify(TIMEOUT);
        assertFalse(closed.get());
    }
}
