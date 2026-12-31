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
package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.tool.search.ToolSearchMode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

class RateLimitedModelTest {

    @Test
    void configValidationRejectsInvalidParameters() {
        assertThrows(IllegalArgumentException.class, () -> RateLimitConfig.builder().build());
        assertThrows(
                IllegalArgumentException.class,
                () -> RateLimitConfig.builder().maxRequests(5).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> RateLimitConfig.builder().window(Duration.ofSeconds(10)).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> RateLimitConfig.builder().maxRequests(0).window(Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> RateLimitConfig.builder().maxConcurrentRequests(0));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RateLimitConfig.builder()
                                .maxConcurrentRequests(1)
                                .maxWaitTime(Duration.ofMillis(-1)));
    }

    @Test
    void rateLimitWaitsAsynchronouslyUntilTokenRefills() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        RateLimitConfig config =
                RateLimitConfig.builder()
                        .maxRequests(2)
                        .window(Duration.ofSeconds(10))
                        .burst(2)
                        .build();
        InMemoryModelRateLimiter limiter =
                new InMemoryModelRateLimiter(
                        config, scheduler, () -> scheduler.now(TimeUnit.NANOSECONDS));

        AtomicInteger calls = new AtomicInteger();
        Model delegate =
                stubModel(
                        "test-model",
                        () ->
                                Flux.just(
                                        ChatResponse.builder()
                                                .id("r" + calls.incrementAndGet())
                                                .build()));
        RateLimitedModel model = RateLimitedModel.wrap(delegate, limiter);

        // First two calls consume the burst immediately
        StepVerifier.create(model.stream(List.of(), null, null))
                .expectNextCount(1)
                .verifyComplete();
        StepVerifier.create(model.stream(List.of(), null, null))
                .expectNextCount(1)
                .verifyComplete();
        assertEquals(2, calls.get());

        // Third call waits 5 seconds (10s / 2 req = 5s per token)
        AtomicInteger completed = new AtomicInteger();
        Disposable sub =
                model.stream(List.of(), null, null).subscribe(resp -> completed.incrementAndGet());
        assertEquals(0, completed.get());

        scheduler.advanceTimeBy(Duration.ofSeconds(4));
        assertEquals(0, completed.get());

        scheduler.advanceTimeBy(Duration.ofSeconds(1));
        assertEquals(1, completed.get());
        assertEquals(3, calls.get());
        sub.dispose();
    }

    @Test
    void failFastRejectsImmediatelyWhenBudgetExhausted() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        RateLimitConfig config =
                RateLimitConfig.builder()
                        .maxRequests(1)
                        .window(Duration.ofSeconds(10))
                        .overflowStrategy(RateLimitConfig.OverflowStrategy.FAIL_FAST)
                        .build();
        InMemoryModelRateLimiter limiter =
                new InMemoryModelRateLimiter(
                        config, scheduler, () -> scheduler.now(TimeUnit.NANOSECONDS));

        Model delegate =
                stubModel("gpt-test", () -> Flux.just(ChatResponse.builder().id("ok").build()));
        RateLimitedModel model = RateLimitedModel.wrap(delegate, limiter);

        StepVerifier.create(model.stream(List.of(), null, null))
                .expectNextCount(1)
                .verifyComplete();

        StepVerifier.create(model.stream(List.of(), null, null))
                .expectErrorSatisfies(
                        err -> {
                            assertTrue(err instanceof RateLimitExceededException);
                            RateLimitExceededException rle = (RateLimitExceededException) err;
                            assertEquals("gpt-test", rle.getModelName());
                            assertNotNull(rle.getRetryAfter());
                            assertTrue(rle.getRetryAfter().toSeconds() >= 9);
                        })
                .verify();
    }

    @Test
    void maxWaitTimeFailsWhenWaitExceedsBound() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        RateLimitConfig config =
                RateLimitConfig.builder()
                        .maxRequests(1)
                        .window(Duration.ofSeconds(60))
                        .maxWaitTime(Duration.ofSeconds(2))
                        .build();
        InMemoryModelRateLimiter limiter =
                new InMemoryModelRateLimiter(
                        config, scheduler, () -> scheduler.now(TimeUnit.NANOSECONDS));

        Model delegate =
                stubModel(
                        "bounded-model", () -> Flux.just(ChatResponse.builder().id("ok").build()));
        RateLimitedModel model = RateLimitedModel.wrap(delegate, limiter);

        StepVerifier.create(model.stream(List.of(), null, null))
                .expectNextCount(1)
                .verifyComplete();

        AtomicInteger errors = new AtomicInteger();
        model.stream(List.of(), null, null)
                .subscribe(
                        resp -> {},
                        err -> {
                            if (err instanceof RateLimitExceededException) {
                                errors.incrementAndGet();
                            }
                        });

        scheduler.advanceTimeBy(Duration.ofSeconds(1));
        assertEquals(0, errors.get());

        scheduler.advanceTimeBy(Duration.ofSeconds(2));
        assertEquals(1, errors.get());
    }

    @Test
    void concurrencyLimitReleasesOnCompletionErrorAndCancellation() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        RateLimitConfig config = RateLimitConfig.maxConcurrency(1);
        InMemoryModelRateLimiter limiter =
                new InMemoryModelRateLimiter(
                        config, scheduler, () -> scheduler.now(TimeUnit.NANOSECONDS));

        Sinks.Many<ChatResponse> firstSink = Sinks.many().unicast().onBackpressureBuffer();
        Sinks.Many<ChatResponse> secondSink = Sinks.many().unicast().onBackpressureBuffer();
        AtomicInteger invocations = new AtomicInteger();
        Model delegate =
                stubModel(
                        "concurrent-model",
                        () -> {
                            int n = invocations.incrementAndGet();
                            if (n == 1) {
                                return firstSink.asFlux();
                            }
                            if (n == 2) {
                                return secondSink.asFlux();
                            }
                            return Flux.just(ChatResponse.builder().id("third").build());
                        });

        RateLimitedModel model = RateLimitedModel.wrap(delegate, limiter);

        // First stream holds the single concurrency permit
        Disposable firstSub = model.stream(List.of(), null, null).subscribe();
        assertEquals(1, invocations.get());

        // Second stream queues until first cancels
        Disposable secondSub = model.stream(List.of(), null, null).subscribe();
        assertEquals(1, invocations.get());

        // Cancelling first stream releases the permit and starts second stream
        firstSub.dispose();
        assertEquals(2, invocations.get());

        // Failing second stream releases the permit for third stream
        secondSink.tryEmitError(new RuntimeException("boom"));
        secondSub.dispose();

        StepVerifier.create(model.stream(List.of(), null, null))
                .expectNextMatches(resp -> "third".equals(resp.getId()))
                .verifyComplete();
        assertEquals(3, invocations.get());
    }

    @Test
    void sharedLimiterCoordinatesMultipleModelsAndDelegatesCapabilities() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        RateLimitConfig config =
                RateLimitConfig.builder()
                        .maxRequests(1)
                        .window(Duration.ofSeconds(30))
                        .overflowStrategy(RateLimitConfig.OverflowStrategy.FAIL_FAST)
                        .build();
        InMemoryModelRateLimiter shared =
                new InMemoryModelRateLimiter(
                        config, scheduler, () -> scheduler.now(TimeUnit.NANOSECONDS));

        Model richDelegate =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(ChatResponse.builder().id("ok").build());
                    }

                    @Override
                    public String getModelName() {
                        return "rich-model";
                    }

                    @Override
                    public boolean observesProviderAttempts() {
                        return true;
                    }

                    @Override
                    public ToolSearchMode getToolSearchMode() {
                        return ToolSearchMode.CLIENT;
                    }

                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        return true;
                    }

                    @Override
                    public boolean supportsNativeStructuredOutputWithTools() {
                        return false;
                    }

                    @Override
                    public boolean supportsToolChoiceSpecific() {
                        return true;
                    }

                    @Override
                    public int getContextWindowSize() {
                        return 128000;
                    }
                };

        RateLimitedModel modelA = RateLimitedModel.wrap(richDelegate, shared);
        RateLimitedModel modelB = RateLimitedModel.wrap(richDelegate, shared);

        assertEquals("rich-model", modelA.getModelName());
        assertTrue(modelA.observesProviderAttempts());
        assertEquals(ToolSearchMode.CLIENT, modelA.getToolSearchMode());
        assertTrue(modelA.supportsNativeStructuredOutput());
        assertEquals(false, modelA.supportsNativeStructuredOutputWithTools());
        assertTrue(modelA.supportsToolChoiceSpecific());
        assertEquals(128000, modelA.getContextWindowSize());

        // modelA consumes the shared budget; modelB is immediately rejected
        StepVerifier.create(modelA.stream(List.of(), null, null))
                .expectNextCount(1)
                .verifyComplete();
        StepVerifier.create(modelB.stream(List.of(), null, null))
                .expectError(RateLimitExceededException.class)
                .verify();
    }

    @Test
    void synchronousDelegateFailureReleasesPermit() {
        var failure = new IllegalStateException("stream creation failed");
        AtomicInteger calls = new AtomicInteger();
        var model =
                RateLimitedModel.wrap(
                        stubModel(
                                "test",
                                () -> {
                                    if (calls.getAndIncrement() == 0) {
                                        throw failure;
                                    }
                                    return Flux.empty();
                                }),
                        singleSlotFailFast());

        var stream = model.stream(List.of(), null, null);
        StepVerifier.create(stream).expectErrorMatches(error -> error == failure).verify();
        StepVerifier.create(stream).verifyComplete();
        assertEquals(2, calls.get());
    }

    @Test
    void cancellationBeforeDemandReleasesUndeliveredPermit() {
        var limiter = new InMemoryModelRateLimiter(singleSlotFailFast());
        var subscriber =
                new BaseSubscriber<ModelRateLimiter.Permit>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                        // Leave the permit buffered in the Mono until cancellation.
                    }
                };
        limiter.acquire("test").subscribe(subscriber);
        subscriber.cancel();

        StepVerifier.create(limiter.acquire("test"))
                .assertNext(ModelRateLimiter.Permit::release)
                .verifyComplete();
    }

    @Test
    void asyncCompletionReleasesPermitBeforeChainedSubscription() {
        Sinks.Many<ChatResponse> first = Sinks.many().unicast().onBackpressureBuffer();
        AtomicInteger calls = new AtomicInteger();
        var model =
                RateLimitedModel.wrap(
                        stubModel(
                                "test",
                                () -> calls.getAndIncrement() == 0 ? first.asFlux() : Flux.empty()),
                        singleSlotFailFast());
        var stream = model.stream(List.of(), null, null);

        StepVerifier.create(stream.thenMany(stream))
                .then(() -> first.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST))
                .verifyComplete();
        assertEquals(2, calls.get());
    }

    @Test
    void asyncFailureReleasesPermitBeforeRetry() {
        Sinks.Many<ChatResponse> first = Sinks.many().unicast().onBackpressureBuffer();
        AtomicInteger calls = new AtomicInteger();
        var model =
                RateLimitedModel.wrap(
                        stubModel(
                                "test",
                                () -> calls.getAndIncrement() == 0 ? first.asFlux() : Flux.empty()),
                        singleSlotFailFast());

        StepVerifier.create(model.stream(List.of(), null, null).retry(1))
                .then(
                        () ->
                                first.emitError(
                                        new IllegalStateException("retry me"),
                                        Sinks.EmitFailureHandler.FAIL_FAST))
                .verifyComplete();
        assertEquals(2, calls.get());
    }

    private static RateLimitConfig singleSlotFailFast() {
        return RateLimitConfig.builder()
                .maxConcurrentRequests(1)
                .overflowStrategy(RateLimitConfig.OverflowStrategy.FAIL_FAST)
                .build();
    }

    private static Model stubModel(
            String name, java.util.function.Supplier<Flux<ChatResponse>> streamSupplier) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return streamSupplier.get();
            }

            @Override
            public String getModelName() {
                return name;
            }
        };
    }
}
