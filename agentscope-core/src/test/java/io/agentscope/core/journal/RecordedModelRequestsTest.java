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
package io.agentscope.core.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class RecordedModelRequestsTest {
    private static final GenerateOptions OPTIONS =
            GenerateOptions.builder()
                    .executionConfig(
                            ExecutionConfig.builder()
                                    .maxAttempts(2)
                                    .initialBackoff(Duration.ofMillis(1))
                                    .maxBackoff(Duration.ofMillis(1))
                                    .build())
                    .build();

    private static ChatResponse usage(int input, int output) {
        return ChatResponse.builder()
                .content(List.of())
                .usage(new ChatUsage(input, output, 0))
                .build();
    }

    private static ChatResponse answer() {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text("answer").build()))
                .build();
    }

    private static Model model(Supplier<Flux<ChatResponse>> source, boolean observed) {
        return new Model() {
            public String getModelName() {
                return "fixture";
            }

            public boolean observesProviderAttempts() {
                return observed;
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                var response = Flux.defer(source);
                return observed
                        ? ModelUtils.applyTimeoutAndRetry(
                                response, options, options, "fixture", "test")
                        : response;
            }
        };
    }

    private static final class Fixture implements AutoCloseable {
        final ThreadJournal log;
        final InvocationRecorder recorder;
        final RuntimeContext context;

        Fixture(boolean spyLog) {
            this(spyLog, null);
        }

        Fixture(boolean spyLog, BooleanSupplier startupWorker) {
            var stored =
                    new InMemoryThreadJournalStore()
                            .open(new ThreadKey("u", "a", "s", "main"), null);
            log = spyLog ? spy(stored) : stored;
            recorder = new InvocationRecorder(log, "turn", "run", null);
            var state = AgentState.builder().sessionId("s").threadId("main").build();
            context =
                    RuntimeContext.builder().put(InvocationRecorder.CONTEXT_KEY, recorder).build();
            context.setAgentState(state);
            if (startupWorker == null) recorder.start(List.of(), state).block();
            else recorder.start(List.of(), state, true, startupWorker).block();
            recorder.step(3);
        }

        void call(Model model) {
            RecordedModels.wrap(model, context, "REASONING").stream(List.of(), List.of(), OPTIONS)
                    .blockLast(Duration.ofSeconds(5));
        }

        List<JournalEvent> facts(String type) {
            return log.readAfter(0, 200).stream().filter(e -> type.equals(e.type())).toList();
        }

        public void close() {
            recorder.close();
        }
    }

    @Test
    void retriesRecordDistinctRequestsAndRetainUsageBeforeAnEmptyTrailer() {
        try (var fixture = new Fixture(false)) {
            var calls = new AtomicInteger();
            fixture.call(
                    model(
                            () -> {
                                int attempt = calls.incrementAndGet();
                                assertEquals(
                                        attempt, fixture.facts("model/request_started").size());
                                return attempt == 1
                                        ? Flux.concat(
                                                Flux.just(usage(2, 0)),
                                                Flux.error(new IllegalStateException("retry")))
                                        : Flux.just(usage(10, 5), answer());
                            },
                            true));
            var starts = fixture.facts("model/request_started");
            var ends = fixture.facts("model/request_ended");
            assertEquals(2, starts.size());
            assertEquals(2, ends.size());
            assertNotEquals(
                    starts.get(0).data().get("requestId"), starts.get(1).data().get("requestId"));
            assertEquals(List.of(1, 2), starts.stream().map(e -> e.data().get("attempt")).toList());
            assertEquals("run", starts.get(0).executionRunId());
            assertEquals(fixture.recorder.stepId(), starts.get(0).data().get("stepId"));
            assertEquals(3, starts.get(0).data().get("iteration"));
            assertEquals("failed", ends.get(0).data().get("status"));
            assertEquals(false, ends.get(0).data().get("usageComplete"));
            assertEquals(true, ends.get(1).data().get("usageComplete"));
            assertEquals(10, ((Map<?, ?>) ends.get(1).data().get("usage")).get("inputTokens"));
            assertTrue(((Number) ends.get(1).data().get("durationMillis")).longValue() >= 0);
            var logical = fixture.facts("model/end").get(0).data();
            assertEquals("provider_attempts", logical.get("requestObservation"));
            assertEquals(2, logical.get("observedRequests"));
            assertEquals(5, ((Map<?, ?>) logical.get("usage")).get("outputTokens"));
        }
    }

    @Test
    void firstProviderAttemptAndCheckpointHaveOneAcknowledgement() {
        try (var fixture = new Fixture(true)) {
            var commits = new ArrayList<List<String>>();
            doAnswer(
                            invocation -> {
                                List<JournalEvent> events = invocation.getArgument(3);
                                var types = events.stream().map(JournalEvent::type).toList();
                                if (types.contains("model/request_started")) commits.add(types);
                                return invocation.callRealMethod();
                            })
                    .when(fixture.log)
                    .commit(any(), anyString(), anyLong(), anyList());
            var calls = new AtomicInteger();
            fixture.call(
                    model(
                            () -> {
                                int attempt = calls.getAndIncrement();
                                assertEquals(attempt + 1, commits.size());
                                return attempt == 0
                                        ? Flux.error(new IllegalStateException("retry"))
                                        : Flux.just(answer());
                            },
                            true));
            assertTrue(
                    commits.get(0)
                            .containsAll(
                                    List.of(
                                            "state/checkpoint",
                                            "request/prepared",
                                            "model/dispatch",
                                            "model/request_started")));
            assertFalse(commits.get(1).contains("request/prepared"));
            assertEquals(2, calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void firstProviderCommitReusesOnlyABlockingPreparationWorker(boolean blocking) {
        var preparation = new AtomicReference<Thread>();
        try (var fixture = new Fixture(true, () -> Thread.currentThread() == preparation.get())) {
            var commits = new AtomicInteger();
            doAnswer(
                            invocation -> {
                                List<JournalEvent> events = invocation.getArgument(3);
                                var types = events.stream().map(JournalEvent::type).toList();
                                if (types.contains("model/request_started")) {
                                    if (commits.incrementAndGet() == 1) {
                                        assertTrue(types.contains("run/start"));
                                        if (blocking)
                                            assertSame(preparation.get(), Thread.currentThread());
                                        else assertTrue(JournalSchedulers.onCommitWorker());
                                    } else {
                                        assertFalse(types.contains("run/start"));
                                        assertTrue(JournalSchedulers.onCommitWorker());
                                    }
                                }
                                return invocation.callRealMethod();
                            })
                    .when(fixture.log)
                    .commit(any(), anyString(), anyLong(), anyList());
            var calls = new AtomicInteger();
            var observed =
                    model(
                            () -> {
                                var attempt = calls.incrementAndGet();
                                assertEquals(attempt, commits.get());
                                return attempt == 1
                                        ? Flux.error(new IllegalStateException("retry"))
                                        : Flux.just(answer());
                            },
                            true);
            Mono.defer(
                            () -> {
                                preparation.set(Thread.currentThread());
                                return RecordedModels.wrap(observed, fixture.context, "REASONING")
                                        .stream(List.of(), List.of(), OPTIONS)
                                        .then();
                            })
                    .subscribeOn(blocking ? Schedulers.boundedElastic() : Schedulers.parallel())
                    .block(Duration.ofSeconds(5));
            assertEquals(2, calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void backgroundModelsDoNotCheckpointConcurrentStateChanges(boolean observed) {
        try (var fixture = new Fixture(false)) {
            var state = fixture.context.getAgentState();
            var checkpoints = fixture.facts("state/checkpoint").size();
            state.contextMutable()
                    .add(Msg.builder().role(MsgRole.USER).textContent("in progress").build());
            RecordedModels.wrapBackground(
                            model(() -> Flux.just(answer()), observed),
                            fixture.context,
                            "BACKGROUND")
                    .stream(List.of(), List.of(), OPTIONS)
                    .blockLast(Duration.ofSeconds(5));
            assertEquals(checkpoints, fixture.facts("state/checkpoint").size());
            assertEquals(1, fixture.facts("request/prepared").size());
            assertEquals(1, fixture.facts("model/end").size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachSubscriptionUsesItsOwnRecorder(boolean background) {
        try (var first = new Fixture(false);
                var second = new Fixture(false)) {
            var source = model(() -> Flux.just(answer()), false);
            var wrapped =
                    background
                            ? RecordedModels.wrapBackground(source, first.context, "BACKGROUND")
                            : RecordedModels.wrap(source, first.context, "REASONING");
            var stream = wrapped.stream(List.of(), List.of(), OPTIONS);
            stream.blockLast(Duration.ofSeconds(5));
            first.recorder
                    .finish(first.context.getAgentState(), "completed")
                    .block(Duration.ofSeconds(5));

            first.context.put(InvocationRecorder.CONTEXT_KEY, second.recorder);
            first.context.setAgentState(second.context.getAgentState());
            stream.blockLast(Duration.ofSeconds(5));
            assertEquals(1, first.facts("model/end").size());
            assertEquals(1, second.facts("model/end").size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reusedContextWithoutRecorderBehavesLikeUnwrappedModel(boolean background) {
        try (var fixture = new Fixture(false)) {
            var result = answer();
            var source = model(() -> Flux.just(result), false);
            var wrapped =
                    background
                            ? RecordedModels.wrapBackground(source, fixture.context, "BACKGROUND")
                            : RecordedModels.wrap(source, fixture.context, "REASONING");
            var stream = wrapped.stream(List.of(), List.of(), OPTIONS);
            assertSame(result, stream.blockLast(Duration.ofSeconds(5)));
            fixture.context.put(InvocationRecorder.CONTEXT_KEY, null);
            assertSame(result, stream.blockLast(Duration.ofSeconds(5)));
            assertEquals(1, fixture.facts("model/end").size());
        }
    }

    @Test
    void finishingBeforeBackgroundRegistrationDoesNotPrepareARequest() {
        try (var fixture = new Fixture(false)) {
            var recorder = spy(fixture.recorder);
            fixture.context.put(InvocationRecorder.CONTEXT_KEY, recorder);
            doAnswer(
                            invocation -> {
                                fixture.recorder.finalizationStep();
                                return fixture.recorder.trackAuxiliaryOutcome(
                                        invocation.getArgument(0));
                            })
                    .when(recorder)
                    .trackAuxiliaryOutcome(any());
            var calls = new AtomicInteger();
            var source =
                    model(
                            () -> {
                                calls.incrementAndGet();
                                return Flux.just(answer());
                            },
                            false);
            RecordedModels.wrapBackground(source, fixture.context, "BACKGROUND").stream(
                            List.of(), List.of(), OPTIONS)
                    .blockLast(Duration.ofSeconds(5));
            fixture.recorder
                    .finish(fixture.context.getAgentState(), "completed")
                    .block(Duration.ofSeconds(3));
            assertEquals(1, fixture.facts("run/end").size());
            assertEquals(0, calls.get());
            assertTrue(fixture.facts("request/prepared").isEmpty());
            assertTrue(fixture.facts("model/end").isEmpty());
        }
    }

    @Test
    void backgroundModelRejectsASecondSubscriptionWithoutLosingTheFirst() throws Exception {
        try (var fixture = new Fixture(false)) {
            var first = Mockito.mock(Subscription.class);
            var second = Mockito.mock(Subscription.class);
            var subscribed = new CountDownLatch(1);
            var provider =
                    new Flux<ChatResponse>() {
                        @Override
                        public void subscribe(CoreSubscriber<? super ChatResponse> subscriber) {
                            subscriber.onSubscribe(first);
                            subscriber.onSubscribe(second);
                            subscribed.countDown();
                        }
                    };
            var reply =
                    RecordedModels.wrapBackground(
                                    model(() -> provider, false), fixture.context, "BACKGROUND")
                            .stream(List.of(), List.of(), OPTIONS)
                            .subscribe();
            try {
                assertTrue(subscribed.await(5, TimeUnit.SECONDS));
                Mockito.verify(second).cancel();
            } finally {
                reply.dispose();
            }
            Mockito.verify(first).cancel();
            fixture.recorder
                    .finish(fixture.context.getAgentState(), "completed")
                    .block(Duration.ofSeconds(3));
        }
    }

    @Test
    void finishingCancelsBackgroundModelWithoutCallerRegistration() throws Exception {
        try (var fixture = new Fixture(false)) {
            var started = new CountDownLatch(1);
            var cancellations = new AtomicInteger();
            var provider =
                    Flux.<ChatResponse>never()
                            .doOnSubscribe(ignored -> started.countDown())
                            .doOnCancel(cancellations::incrementAndGet);
            RecordedModels.wrapBackground(
                            model(() -> provider, false), fixture.context, "BACKGROUND")
                    .stream(List.of(), List.of(), OPTIONS)
                    .subscribe();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            fixture.recorder
                    .finish(fixture.context.getAgentState(), "completed")
                    .block(Duration.ofSeconds(3));
            assertEquals(1, cancellations.get());
            var endings = fixture.facts("model/end");
            assertEquals(1, endings.size());
            assertEquals("cancelled", endings.get(0).data().get("status"));
            assertTrue(endings.get(0).seq() < fixture.facts("run/end").get(0).seq());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void throwingProviderCleanupCannotStrandTheBackgroundJournal(boolean observed)
            throws Exception {
        try (var fixture = new Fixture(false)) {
            var started = new CountDownLatch(1);
            var provider =
                    Flux.<ChatResponse>create(
                            sink -> {
                                sink.onCancel(
                                        () -> {
                                            throw new IllegalStateException("provider cleanup");
                                        });
                                started.countDown();
                            });
            var subscription =
                    RecordedModels.wrapBackground(
                                    model(() -> provider, observed), fixture.context, "BACKGROUND")
                            .stream(List.of(), List.of(), OPTIONS)
                            .subscribe();
            fixture.recorder.cancelOnFinish(subscription);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            fixture.recorder
                    .finish(fixture.context.getAgentState(), "completed")
                    .block(Duration.ofSeconds(3));
            var endings = fixture.facts("model/end");
            assertEquals(1, endings.size());
            assertEquals("cancelled", endings.get(0).data().get("status"));
            assertTrue(endings.get(0).seq() < fixture.facts("run/end").get(0).seq());
        }
    }

    @Test
    void finishingDoesNotWaitForAnAdapterThatHasNotStartedARequest() throws Exception {
        try (var fixture = new Fixture(false)) {
            var entered = new CountDownLatch(1);
            var release = new CompletableFuture<Void>();
            var stopped = new CountDownLatch(1);
            var selector = spy(model(Flux::never, true));
            doAnswer(
                    invocation -> {
                        entered.countDown();
                        // Simulate synchronous adapter setup that cannot be interrupted.
                        release.join();
                        Flux<?> response = (Flux<?>) invocation.callRealMethod();
                        return response.doFinally(signal -> stopped.countDown());
                    })
                    .when(selector)
                    .stream(any(), any(), any());
            var subscription =
                    RecordedModels.wrapBackground(selector, fixture.context, "BACKGROUND").stream(
                                    List.of(), List.of(), OPTIONS)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
            fixture.recorder.cancelOnFinish(subscription);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                fixture.recorder
                        .finish(fixture.context.getAgentState(), "completed")
                        .block(Duration.ofSeconds(3));
            } finally {
                release.complete(null);
            }
            assertTrue(stopped.await(5, TimeUnit.SECONDS));
            assertTrue(fixture.facts("request/prepared").isEmpty());
            assertTrue(fixture.facts("model/request_started").isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void finishWaitsForBackgroundOutcomeAlreadyInProgress(boolean failed) throws Exception {
        try (var fixture = new Fixture(false)) {
            var terminal = Sinks.<ChatResponse>one();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            // Install the gate only after the provider starts so it holds the outcome, not
            // dispatch.
            var started = new CountDownLatch(1);
            var source =
                    spy(
                            model(
                                    () ->
                                            terminal.asMono()
                                                    .flux()
                                                    .doOnSubscribe(s -> started.countDown()),
                                    false));
            var subscription =
                    RecordedModels.wrapBackground(source, fixture.context, "BACKGROUND").stream(
                                    List.of(), List.of(), OPTIONS)
                            .subscribe(ignored -> {}, ignored -> {});
            fixture.recorder.cancelOnFinish(subscription);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            doAnswer(
                            invocation -> {
                                entered.countDown();
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                                return "fixture";
                            })
                    .when(source)
                    .getModelName();
            Schedulers.boundedElastic()
                    .schedule(
                            () -> {
                                if (failed)
                                    terminal.tryEmitError(new IllegalStateException("selection"));
                                else terminal.tryEmitValue(answer());
                            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var finished =
                        fixture.recorder
                                .finish(fixture.context.getAgentState(), "completed")
                                .toFuture();
                assertTrue(fixture.facts("run/end").isEmpty());
                release.countDown();
                finished.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            var endings = fixture.facts("model/end");
            assertEquals(1, endings.size());
            assertEquals(failed ? "failed" : "completed", endings.get(0).data().get("status"));
            assertTrue(endings.get(0).seq() < fixture.facts("run/end").get(0).seq());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void finishingDuringBackgroundPreparationRecordsCancellationBeforeRunEnd(boolean observed)
            throws Exception {
        try (var fixture = new Fixture(true)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(
                            invocation -> {
                                List<JournalEvent> events = invocation.getArgument(3);
                                if (events.stream()
                                        .anyMatch(e -> e.type().equals("request/prepared"))) {
                                    entered.countDown();
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                }
                                return invocation.callRealMethod();
                            })
                    .when(fixture.log)
                    .commit(any(), anyString(), anyLong(), anyList());
            var started = new AtomicInteger();
            var model =
                    model(
                            () -> {
                                started.incrementAndGet();
                                return Flux.just(answer());
                            },
                            observed);
            var subscription =
                    RecordedModels.wrapBackground(model, fixture.context, "BACKGROUND").stream(
                                    List.of(), List.of(), OPTIONS)
                            .subscribe();
            fixture.recorder.cancelOnFinish(subscription);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var finished =
                        fixture.recorder
                                .finish(fixture.context.getAgentState(), "completed")
                                .toFuture();
                release.countDown();
                finished.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertEquals(0, started.get());
            var endings = fixture.facts("model/end");
            assertEquals(1, endings.size());
            assertEquals("cancelled", endings.get(0).data().get("status"));
            assertTrue(endings.get(0).seq() < fixture.facts("run/end").get(0).seq());
        }
    }

    @Test
    void cancellationWhileFirstCommitIsPendingDoesNotSubscribeTheProvider() throws Exception {
        try (var fixture = new Fixture(true)) {
            var writeEntered = new CountDownLatch(1);
            var releaseWrite = new CountDownLatch(1);
            var acknowledged = new CountDownLatch(1);
            var providerStarted = new CountDownLatch(1);
            doAnswer(
                            invocation -> {
                                List<JournalEvent> events = invocation.getArgument(3);
                                if (events.stream()
                                        .noneMatch(e -> e.type().equals("model/request_started")))
                                    return invocation.callRealMethod();
                                writeEntered.countDown();
                                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
                                try {
                                    return invocation.callRealMethod();
                                } finally {
                                    acknowledged.countDown();
                                }
                            })
                    .when(fixture.log)
                    .commit(any(), anyString(), anyLong(), anyList());
            var subscription =
                    RecordedModels.wrap(
                                    model(
                                            () -> {
                                                providerStarted.countDown();
                                                return Flux.just(answer());
                                            },
                                            true),
                                    fixture.context,
                                    "REASONING")
                            .stream(List.of(), List.of(), OPTIONS)
                            .subscribe();
            try {
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS));
                subscription.dispose();
            } finally {
                releaseWrite.countDown();
            }
            assertTrue(acknowledged.await(5, TimeUnit.SECONDS));
            assertFalse(providerStarted.await(500, TimeUnit.MILLISECONDS));
            var ending = fixture.facts("model/request_ended");
            assertEquals(1, ending.size());
            assertEquals("cancelled", ending.get(0).data().get("status"));
        }
    }

    @Test
    void failurePreparingAnObservedProviderLeavesNoStartedAttempt() {
        var invalid =
                new Model() {
                    public String getModelName() {
                        return "invalid";
                    }

                    public boolean observesProviderAttempts() {
                        return true;
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        throw new IllegalArgumentException("provider configuration");
                    }
                };
        try (var fixture = new Fixture(false)) {
            var failure = assertThrows(IllegalArgumentException.class, () -> fixture.call(invalid));
            assertEquals("provider configuration", failure.getMessage());
            assertTrue(fixture.facts("model/request_started").isEmpty());
            assertTrue(fixture.facts("model/end").isEmpty());
        }
    }

    @Test
    void unknownFinalAttemptUsageDoesNotInheritFailedAttemptUsage() {
        try (var fixture = new Fixture(false)) {
            var calls = new AtomicInteger();
            fixture.call(
                    model(
                            () ->
                                    calls.incrementAndGet() == 1
                                            ? Flux.concat(
                                                    Flux.just(usage(9, 1)),
                                                    Flux.error(new IllegalStateException("retry")))
                                            : Flux.just(answer()),
                            true));
            var end = fixture.facts("model/request_ended").get(1).data();
            assertNull(end.get("usage"));
            assertEquals(false, end.get("usageComplete"));
            assertNull(fixture.facts("model/end").get(0).data().get("usage"));
        }
    }

    @Test
    void uninstrumentedModelsReportCallVisibilityWithoutInventingProviderRequests() {
        try (var fixture = new Fixture(false)) {
            fixture.call(model(() -> Flux.just(usage(7, 4), answer()), false));
            assertTrue(fixture.facts("model/request_started").isEmpty());
            var end = fixture.facts("model/end").get(0).data();
            assertEquals("model_call", end.get("requestObservation"));
            assertEquals(0, end.get("observedRequests"));
            assertEquals(7, ((Map<?, ?>) end.get("usage")).get("inputTokens"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"model/request_started", "model/request_ended"})
    void requestRecordingFailureDoesNotRetryProviderEffects(String rejectedType) {
        try (var fixture = new Fixture(true)) {
            var rejected = new AtomicInteger();
            var calls = new AtomicInteger();
            doAnswer(
                            invocation -> {
                                List<JournalEvent> events = invocation.getArgument(3);
                                if (events.stream().anyMatch(e -> rejectedType.equals(e.type()))) {
                                    rejected.incrementAndGet();
                                    throw new JournalException("request evidence unavailable");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(fixture.log)
                    .commit(any(), anyString(), anyLong(), anyList());
            var failure =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    fixture.call(
                                            model(
                                                    () -> {
                                                        calls.incrementAndGet();
                                                        return Flux.just(usage(3, 1));
                                                    },
                                                    true)));
            assertTrue(JournalException.causedBy(failure));
            assertEquals("model/request_started".equals(rejectedType) ? 0 : 1, calls.get());
            assertEquals(1, rejected.get());
        }
    }
}
