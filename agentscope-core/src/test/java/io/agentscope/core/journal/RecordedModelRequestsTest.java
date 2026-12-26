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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Msg;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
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

    @Test
    void recordedModelPreservesStructuredOutputCapabilities() {
        try (var fixture = new Fixture(false)) {
            var delegate = mock(Model.class);
            var rejection = new IllegalArgumentException("unsupported tool choice");
            when(delegate.supportsToolChoiceSpecific()).thenReturn(true);
            when(delegate.supportsToolChoiceSpecific(OPTIONS)).thenReturn(false);
            when(delegate.canDisableThinking(OPTIONS)).thenReturn(true);
            when(delegate.isToolChoiceRejected(rejection)).thenReturn(true);
            var recorded = RecordedModels.wrap(delegate, fixture.context, "SUMMARY");
            assertTrue(recorded.supportsToolChoiceSpecific());
            assertFalse(recorded.supportsToolChoiceSpecific(OPTIONS));
            assertTrue(recorded.canDisableThinking(OPTIONS));
            assertTrue(recorded.isToolChoiceRejected(rejection));
        }
    }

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
