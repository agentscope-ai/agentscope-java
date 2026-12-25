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

package io.agentscope.durable.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkerRuntimeTest {
    @TempDir Path directory;
    private final ExecutionRequest request =
            new ExecutionRequest(
                    "execution",
                    new ThreadKey(new SessionKey("namespace", "session"), "main"),
                    "turn",
                    new ToolCall("call", "remote", "job", DurableJson.value(Map.of())));

    @Test
    void handsPublishesLiveOutputAndProgressEvenWhenTheBrainIsOffline() throws Exception {
        var feed = LiveEvents.local();
        var seen = new CopyOnWriteArrayList<LiveEvent>();
        var observed = new CountDownLatch(2);
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(true, true, false));
        var terminal =
                new ExecutionResult(
                        ExecutionState.SUCCEEDED,
                        request.executionId(),
                        DurableJson.value("artifact://final"),
                        null);
        when(provider.startExecution(eq(request), any()))
                .thenAnswer(
                        call -> {
                            Executor.Preview preview = call.getArgument(1);
                            preview.progress(DurableJson.value(Map.of("percent", 75)));
                            preview.output(new OutputPage(0, 3, "YWJj", 3, false, null));
                            return terminal;
                        });
        try (var records = JdbcRecordStore.sqlite(directory.resolve("live-only.db"));
                var subscription =
                        feed.subscribe(
                                event -> {
                                    seen.add(event);
                                    if (event.data().has("progress")
                                            || event.type().equals("tool.output.delta"))
                                        observed.countDown();
                                })) {
            var store = new TransactionalExecutionStore(records);
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .liveEvents(feed)
                            .build()) {
                worker.localExecutor().startExecution(request);
                assertTrue(store.pendingPublications(1).isEmpty());
                worker.tick();
                assertTrue(observed.await(5, TimeUnit.SECONDS));
            }
            var key = store.keys(null, 1).get(0);
            var decisions = store.pendingEvents(key, 16);
            assertEquals(List.of(ExecutionMessages.event(request, 1, terminal)), decisions);
            assertEquals(
                    Boolean.TRUE,
                    records.snapshot(
                            key,
                            tx ->
                                    tx.get("output:0") == null
                                            && tx.get("event:00000000000000000002") == null));
            assertTrue(
                    seen.stream()
                            .allMatch(
                                    e ->
                                            e.session().equals(request.session())
                                                    && e.threadId().equals("main")
                                                    && e.data()
                                                            .path("callId")
                                                            .asText()
                                                            .equals("call")));
            assertTrue(
                    seen.stream()
                            .anyMatch(
                                    e -> e.data().path("progress").path("percent").asInt() == 75));
            assertTrue(seen.stream().anyMatch(e -> e.data().path("data").asText().equals("YWJj")));
        }
    }

    @Test
    void aBlockedSubscriberAndFullQueueDoNotDelayTheTerminalCommit() throws Exception {
        var feed = LiveEvents.local();
        var blocked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var terminal =
                new ExecutionResult(
                        ExecutionState.SUCCEEDED,
                        request.executionId(),
                        DurableJson.value("done"),
                        null);
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(true, true, false));
        when(provider.startExecution(eq(request), any()))
                .thenAnswer(
                        call -> {
                            assertTrue(blocked.await(5, TimeUnit.SECONDS));
                            Executor.Preview preview = call.getArgument(1);
                            for (int i = 0; i < 600; i++) preview.progress(DurableJson.value(i));
                            return terminal;
                        });
        try (var records = JdbcRecordStore.sqlite(directory.resolve("dropped-previews.db"));
                var subscription =
                        feed.subscribe(
                                event -> {
                                    blocked.countDown();
                                    try {
                                        resume.await();
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                    }
                                    throw new IllegalStateException("subscriber lost");
                                })) {
            var store = new TransactionalExecutionStore(records);
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .liveEvents(feed)
                            .build()) {
                worker.localExecutor().startExecution(request);
                worker.tick();
                assertEquals(terminal, store.query(request));
                assertEquals(1, store.pendingEvents(store.keys(null, 1).get(0), 16).size());
            } finally {
                resume.countDown();
            }
        }
    }

    @Test
    void exposesStableLocalExecutorWithoutBeingAnExecutor() {
        try (var worker = new WorkerRuntime(mock(ExecutionStore.class), Map.of())) {
            assertFalse(Executor.class.isAssignableFrom(WorkerRuntime.class));
            assertSame(worker.localExecutor(), worker.localExecutor());
            assertEquals(
                    new Executor.Capabilities(true, true, true, false),
                    worker.localExecutor().capabilities());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitingOffersRunInOrderOrTransferToAReplacementOnHandoff(boolean handoff)
            throws Exception {
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(true, true, true));
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var ids = new CopyOnWriteArrayList<String>();
        when(provider.startExecution(any()))
                .thenAnswer(
                        call -> {
                            ExecutionRequest req = call.getArgument(0);
                            ids.add(req.executionId());
                            if (req.equals(request)) {
                                entered.countDown();
                                assertTrue(resume.await(15, TimeUnit.SECONDS));
                            }
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    "done",
                                    DurableJson.value("done"),
                                    null);
                        });
        try (var db = JdbcRecordStore.sqlite(directory.resolve("local-offers.db"))) {
            var store = new TransactionalExecutionStore(db, "remote");
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .resolver(route -> provider)
                            .parallelism(1)
                            .build()) {
                var second =
                        new ExecutionRequest(
                                "second", request.thread(), request.turnId(), request.call());
                var third =
                        new ExecutionRequest(
                                "third", request.thread(), request.turnId(), request.call());
                var result = store.admitBatch(List.of(request, second, third));
                try {
                    assertTrue(worker.offer(result.get(0).received().key(), false));
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    assertTrue(worker.offer(result.get(1).received().key(), false));
                    assertTrue(worker.offer(result.get(1).received().key(), false));
                    assertTrue(worker.offer(result.get(2).received().key(), false));
                    if (handoff) worker.quiesceForHandoff();
                } finally {
                    resume.countDown();
                }
                assertTrue(worker.drain(Duration.ofSeconds(10)));
                if (handoff) {
                    assertEquals(List.of(request.executionId()), ids);
                    try (var replacement =
                            WorkerRuntime.builder()
                                    .executionStore(store)
                                    .resolver(route -> provider)
                                    .build()) {
                        replacement.tick();
                    }
                    assertEquals(3, ids.size());
                    assertTrue(ids.containsAll(List.of(second.executionId(), third.executionId())));
                    assertEquals(ExecutionState.SUCCEEDED, store.query(second).state());
                } else {
                    assertEquals(
                            List.of(
                                    request.executionId(),
                                    second.executionId(),
                                    third.executionId()),
                            ids);
                }
                assertEquals(ExecutionState.SUCCEEDED, store.query(third).state());
            }
        }
    }

    @Test
    void queueDiagnosticsDistinguishCapacityWaitsFromProviderWaits() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("queue-health.db"))) {
            var store = new TransactionalExecutionStore(records);
            var leased =
                    new ExecutionRequest(
                            "leased", request.thread(), request.turnId(), request.call());
            var provider =
                    new ExecutionRequest(
                            "provider", request.thread(), request.turnId(), request.call());
            var deferred =
                    new ExecutionRequest(
                            "deferred", request.thread(), request.turnId(), request.call());
            for (var item : List.of(request, leased, provider, deferred)) store.admit(item);
            var lease = Duration.ofMinutes(1);
            store.claim(leased, "worker", lease).orElseThrow();
            var awaiting = store.claim(provider, "worker", lease).orElseThrow();
            store.begin(awaiting);
            store.update(
                    awaiting,
                    new ExecutionResult(ExecutionState.RUNNING, "provider-id", null, null));
            store.release(awaiting, lease);
            store.defer(store.claim(deferred, "worker", lease).orElseThrow(), lease, lease);

            var statistics = store.statistics(10);
            assertEquals(4, statistics.pending());
            assertEquals(1, statistics.readyToStart());
            assertEquals(1, statistics.leased());
            assertEquals(1, statistics.awaitingProvider());
            assertEquals(1, statistics.deferred());
            assertTrue(statistics.oldestPendingAgeMillis() >= statistics.oldestReadyAgeMillis());
            assertFalse(statistics.truncated());
            assertTrue(store.statistics(1).truncated());
        }
    }

    @Test
    void forcedCloseReleasesQueuedCapacityWithoutDispatchAndReplacementContinues()
            throws Exception {
        var held = new CountDownLatch(2);
        var recovered =
                new ExecutionRequest(
                        "recovery", request.thread(), request.turnId(), request.call());
        Executor provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        when(provider.startExecution(request))
                .thenReturn(
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED, "one", DurableJson.value("done"), null));
        when(provider.query(recovered, "original"))
                .thenReturn(
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "original",
                                DurableJson.value("recovered"),
                                null));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("queued-close.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.admit(request);
            store.admit(recovered);
            // 30s for the same reason as staleWorkerCannotPublishResult: a 1s fixture lease
            // expires between claim and release on loaded runners (#4219) and the fenced
            // begin/update/release sequence then fails before the behavior under test.
            var previous = store.claim(recovered, "old", Duration.ofSeconds(30)).orElseThrow();
            store.begin(previous);
            store.update(
                    previous, new ExecutionResult(ExecutionState.RUNNING, "original", null, null));
            store.release(previous, Duration.ZERO);
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .parallelism(1)
                            .recoveryParallelism(1)
                            .pollInterval(Duration.ofMillis(10))
                            .build()) {
                // Hold the pool threads before discovery to reproduce shutdownNow returning jobs
                // that have been counted as active but have not entered their run/finally block.
                for (String name : List.of("workers", "recoveries")) {
                    var field = WorkerRuntime.class.getDeclaredField(name);
                    field.setAccessible(true);
                    ((ExecutorService) field.get(worker))
                            .execute(
                                    () -> {
                                        held.countDown();
                                        try {
                                            new CountDownLatch(1).await();
                                        } catch (InterruptedException stopped) {
                                            Thread.currentThread().interrupt();
                                        }
                                    });
                }
                assertTrue(held.await(5, TimeUnit.SECONDS));
                worker.start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (worker.status().activeStarts() != 1
                        || worker.status().activeRecoveries() != 1) {
                    assertTrue(System.nanoTime() < until, "Discovery did not queue both lanes");
                    pause(10);
                }
                worker.close();
                assertTrue(worker.drain(Duration.ofMillis(100)));
                assertEquals(0, worker.status().activeStarts());
                assertEquals(0, worker.status().activeRecoveries());
                verify(provider, never()).startExecution(any());
                verify(provider, never()).query(any(), any());
                verify(provider, never()).close();
            }
            try (var replacement = new WorkerRuntime(store, Map.of("remote", provider))) {
                replacement.tick();
                assertEquals(
                        ExecutionState.SUCCEEDED,
                        replacement.localExecutor().query(request, null).state());
                assertEquals(
                        ExecutionState.SUCCEEDED,
                        replacement.localExecutor().query(recovered, null).state());
                verify(provider, times(1)).startExecution(request);
                verify(provider, never()).startExecution(recovered);
            }
        }
    }

    @Test
    void saturatedStartsDoNotBlockRecoveryAndDrainPreservesActiveLeases() throws Exception {
        var running = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var renewed = new CountDownLatch(1);
        var recovered =
                new ExecutionRequest(
                        "previous", request.thread(), request.turnId(), request.call());
        Executor provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        when(provider.startExecution(request))
                .thenAnswer(
                        call -> {
                            running.countDown();
                            assertTrue(finish.await(10, TimeUnit.SECONDS));
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    "slow",
                                    DurableJson.value("done"),
                                    null);
                        });
        when(provider.query(recovered, "original"))
                .thenReturn(new ExecutionResult(ExecutionState.RUNNING, "original", null, null));
        when(provider.cancel(recovered, "original"))
                .thenAnswer(
                        call -> {
                            cancelled.countDown();
                            return new ExecutionResult(
                                    ExecutionState.CANCELLED, "original", null, null);
                        });
        try (var records = JdbcRecordStore.sqlite(directory.resolve("lanes.db"))) {
            var store = spy(new TransactionalExecutionStore(records));
            doAnswer(
                            invocation -> {
                                Object cancellation = invocation.callRealMethod();
                                ExecutionStore.Work work = invocation.getArgument(0);
                                if (request.equals(work.request())) renewed.countDown();
                                return cancellation;
                            })
                    .when(store)
                    .renew(any(ExecutionStore.Work.class), any(Duration.class));
            store.admit(recovered);
            var previous = store.claim(recovered, "previous", Duration.ofSeconds(30)).orElseThrow();
            store.begin(previous);
            store.update(
                    previous, new ExecutionResult(ExecutionState.RUNNING, "original", null, null));
            store.release(previous, Duration.ZERO);
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .parallelism(1)
                            .recoveryParallelism(1)
                            // The active request holds this lease while the test walks the
                            // cancellation path. #5050 saw a windows-latest -T1C run where
                            // delayed renewals let the 4s lease expire before the competitor
                            // claim assertion (elapsed 17.24s), so a peer could take the
                            // request over. The renewal interval is observationLease/3
                            // (observationLease caps at 6s), so 12s keeps the happy-path
                            // cadence near-unchanged while tolerating >10s renewal delays.
                            .leaseDuration(Duration.ofSeconds(12))
                            .pollInterval(Duration.ofMillis(10))
                            .build()) {
                worker.localExecutor().startExecution(request);
                worker.start();
                try {
                    // The recovery lane renews the pre-existing lease under scheduler contention;
                    // #4224 saw the first renew miss a 5s latch window on a windows-latest -T1C
                    // run (elapsed 6.5s) while the lane was healthy. 30s is the established
                    // deflake tier (#3726/#3774); the latches still fire as soon as the lane
                    // delivers.
                    assertTrue(running.await(30, TimeUnit.SECONDS));
                    assertTrue(renewed.await(30, TimeUnit.SECONDS));
                    worker.localExecutor().cancel(recovered, null);
                    assertTrue(cancelled.await(30, TimeUnit.SECONDS));
                    assertFalse(worker.drain(Duration.ofMillis(400)));
                    assertFalse(worker.status().accepting());
                    assertEquals(
                            DurableException.Code.UNAVAILABLE,
                            assertThrows(
                                            DurableException.class,
                                            () -> worker.localExecutor().startExecution(request))
                                    .code());
                    assertTrue(store.claim(request, "competitor", Duration.ofSeconds(1)).isEmpty());
                } finally {
                    finish.countDown();
                }
                assertTrue(worker.drain(Duration.ofSeconds(5)));
                assertEquals(
                        ExecutionState.SUCCEEDED,
                        worker.localExecutor().query(request, null).state());
                assertEquals(
                        ExecutionState.CANCELLED,
                        worker.localExecutor().query(recovered, null).state());
                assertEquals(0, worker.status().activeStarts());
                assertEquals(0, worker.statistics(100).pending());
                verify(provider, never()).close();
            }
        }
    }

    @Test
    void retainsHealthyObservationAndHandsOffTheSameProviderHandleOnDrain() throws Exception {
        var observed = new CountDownLatch(3);
        var settled = new AtomicBoolean();
        var otherObserved = new CountDownLatch(1);
        var other =
                new ExecutionRequest("other", request.thread(), request.turnId(), request.call());
        var running = new ExecutionResult(ExecutionState.RUNNING, "original", null, null);
        var completed =
                new ExecutionResult(
                        ExecutionState.SUCCEEDED, "original", DurableJson.value("done"), null);
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        when(provider.startExecution(request)).thenReturn(running);
        when(provider.query(request, "original"))
                .thenAnswer(
                        call -> {
                            observed.countDown();
                            return settled.get() ? completed : running;
                        });
        when(provider.query(other, "other-handle"))
                .thenAnswer(
                        call -> {
                            otherObserved.countDown();
                            return completed;
                        });
        try (var records = JdbcRecordStore.sqlite(directory.resolve("retained-observer.db"))) {
            var store = spy(new TransactionalExecutionStore(records));
            try (var first =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .recoveryParallelism(1)
                            .pollInterval(Duration.ofMillis(20))
                            .build()) {
                first.localExecutor().startExecution(request);
                first.start();
                assertTrue(observed.await(15, TimeUnit.SECONDS));
                assertTrue(store.claim(request, "competitor", Duration.ofSeconds(2)).isEmpty());
                verify(store, times(1)).begin(any());
                verify(store, times(1)).update(any(), eq(running));
                store.admit(other);
                var previous = store.claim(other, "previous", Duration.ofSeconds(5)).orElseThrow();
                store.begin(previous);
                store.update(
                        previous,
                        new ExecutionResult(ExecutionState.RUNNING, "other-handle", null, null));
                store.release(previous, Duration.ZERO);
                assertTrue(otherObserved.await(5, TimeUnit.SECONDS));
                assertTrue(first.drain(Duration.ofSeconds(5)));
            }
            settled.set(true);
            try (var replacement = new WorkerRuntime(store, Map.of("remote", provider))) {
                replacement.tick();
                var result = replacement.localExecutor().query(request, null);
                assertEquals(ExecutionState.SUCCEEDED, result.state());
                assertEquals(completed.result(), result.result());
                verify(provider, times(1)).startExecution(request);
            }
        }
    }

    @Test
    void fixedRoutesAccumulateAndResolveAdmittedJobsAfterRestart() {
        var file = directory.resolve("routes.db");
        var second =
                new ExecutionRequest(
                        "two",
                        request.thread(),
                        request.turnId(),
                        new ToolCall("call-2", "second", "job", DurableJson.value(Map.of())));
        var third =
                new ExecutionRequest(
                        "three",
                        request.thread(),
                        request.turnId(),
                        new ToolCall("call-3", "third", "job", DurableJson.value(Map.of())));
        try (var records = JdbcRecordStore.sqlite(file)) {
            var ledger = new TransactionalExecutionStore(records);
            for (var item : List.of(request, second, third)) ledger.admit(item);
        }
        var one = mock(Executor.class);
        var two = mock(Executor.class);
        var three = mock(Executor.class);
        for (var executor : List.of(one, two, three)) {
            when(executor.capabilities()).thenReturn(new Executor.Capabilities(true, true, true));
            when(executor.startExecution(any()))
                    .thenReturn(
                            new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    "done",
                                    DurableJson.value("done"),
                                    null));
        }
        try (var records = JdbcRecordStore.sqlite(file);
                var worker =
                        WorkerRuntime.builder()
                                .recordStore(records)
                                .executor("remote", one)
                                .executor("second", two)
                                .providers(Map.of("third", three))
                                .build()) {
            worker.tick();
            verify(one).startExecution(request);
            verify(two).startExecution(second);
            verify(three).startExecution(third);
        }
    }

    @Test
    void conflictingRoutesFailWithoutChangingRegistrations() {
        var provider = mock(Executor.class);
        var fixed = WorkerRuntime.builder().executor("remote", provider);
        assertThrows(IllegalArgumentException.class, () -> fixed.executor("remote", provider));
        assertThrows(
                IllegalArgumentException.class,
                () -> fixed.providers(Map.of("other", provider, "remote", provider)));
        fixed.executor("other", provider);
        assertThrows(IllegalStateException.class, () -> fixed.resolver(r -> provider));
        var dynamic = WorkerRuntime.builder().resolver(r -> provider);
        assertThrows(IllegalStateException.class, () -> dynamic.resolver(r -> provider));
        assertThrows(
                IllegalStateException.class, () -> dynamic.providers(Map.of("remote", provider)));
        assertThrows(IllegalStateException.class, () -> dynamic.executor("remote", provider));
    }

    @Test
    void terminalResultSurvivesRestartWithoutRetainingPreviewBytes() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("output-ledger.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.admit(request);
            var work = store.claim(request, "writer", Duration.ofSeconds(5)).orElseThrow();
            store.begin(work);
            store.update(
                    work,
                    new ExecutionResult(
                            ExecutionState.SUCCEEDED, "effect", DurableJson.value("ok"), null));
            assertTrue(store.claim(request, "replacement", Duration.ofSeconds(10)).isEmpty());
            var other =
                    new ExecutionRequest(
                            "other", request.thread(), request.turnId(), request.call());
            store.admit(other);
            try (var replacement =
                    new WorkerRuntime(new TransactionalExecutionStore(records), Map.of())) {
                assertFalse(replacement.localExecutor().capabilities().output());
                assertEquals(
                        ExecutionState.SUCCEEDED,
                        replacement.localExecutor().query(request, null).state());
                assertEquals(1, replacement.statistics(100).pending());
                assertEquals(1, replacement.statistics(100).pendingPublications());
                assertTrue(replacement.statistics(1).truncated());
            }
        }
    }

    @Test
    void identicalUnknownObservationsExhaustTheBudgetAcrossWorkerReplacement() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("same-unknown.db"))) {
            var store = new TransactionalExecutionStore(records, "remote", 2);
            var provider = mock(Executor.class);
            var unknown = ExecutionResult.unknown("provider unreachable");
            when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, false));
            when(provider.startExecution(request)).thenReturn(unknown);
            when(provider.query(request, null)).thenReturn(unknown);
            store.admit(request);
            for (int i = 0; i < 2; i++) {
                try (var worker =
                        WorkerRuntime.builder()
                                .executionStore(new TransactionalExecutionStore(records, "remote"))
                                .executor("remote", provider)
                                .pollInterval(Duration.ofMillis(1))
                                .build()) {
                    worker.tick();
                }
                Thread.sleep(10);
            }
            verify(provider).startExecution(request);
            verify(provider).query(request, null);
            assertTrue(store.query(request).error().contains("external reconciliation required"));
            assertTrue(store.ready(1).isEmpty());
            assertEquals(2, store.pendingEvents(store.keys(null, 1).get(0), 16).size());
        }
    }

    @Test
    void parkedUnknownBudgetIsFrozenAndOnlyExplicitControlReopensIt() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("parked.db"))) {
            var original = new TransactionalExecutionStore(records, "hands", 1);
            original.admit(request);
            var replacement = new TransactionalExecutionStore(records, "hands", 10);
            var lease = Duration.ofSeconds(5);
            var key = replacement.ready(1).get(0);
            var work = replacement.claim(key, "worker", lease).orElseThrow();
            replacement.begin(work);
            replacement.update(work, ExecutionResult.unknown("provider unreachable"));
            replacement.defer(work, lease, lease);
            assertTrue(original.ready(1).isEmpty());
            assertTrue(
                    original.query(request).error().contains("external reconciliation required"));
            assertTrue(original.claim(key, "background", lease).isEmpty());
            var inspector = original.claim(request, "operator", lease).orElseThrow();
            original.release(inspector, Duration.ZERO);
            replacement.cancel(request);
            var cancelling = original.claim(key, "worker", lease).orElseThrow();
            original.update(cancelling, ExecutionResult.unknown("cancel unconfirmed"));
            original.release(cancelling, Duration.ZERO);
            replacement.cancel(request);
            assertTrue(original.ready(true, 1).isEmpty());
        }
    }

    @Test
    void aLateUnknownFromStartCannotExhaustConcurrentCancellationBudget() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("cancel-race.db"))) {
            var store = new TransactionalExecutionStore(records, "hands", 1);
            store.admit(request);
            var work = store.claim(request, "original", Duration.ofSeconds(5)).orElseThrow();
            store.begin(work);
            store.cancel(request);
            store.update(work, ExecutionResult.unknown("start lost"));
            store.release(work, Duration.ZERO);
            assertEquals(List.of(work.key()), store.ready(true, 1));
        }
    }

    @Test
    void deferredRecoverySurvivesReplacementAndCancellationBypassesBackoff() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("backoff.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.admit(request);
            var work = store.claim(request, "first", Duration.ofSeconds(5)).orElseThrow();
            store.begin(work);
            store.update(work, ExecutionResult.unknown("lost reply"));
            store.defer(work, Duration.ofSeconds(5), Duration.ofMinutes(1));
            var replacement = new TransactionalExecutionStore(records);
            assertTrue(replacement.ready(true, 10).isEmpty());
            assertTrue(replacement.claim(request, "second", Duration.ofSeconds(5)).isEmpty());
            assertEquals(1, replacement.statistics(10).unknown());
            replacement.cancel(request);
            assertEquals(1, replacement.ready(true, 10).size());
            var next = replacement.claim(request, "second", Duration.ofSeconds(5)).orElseThrow();
            replacement.defer(next, Duration.ofSeconds(5), Duration.ofMinutes(1));
            records.transaction(
                    next.key(),
                    tx -> {
                        assertEquals(2, tx.get("").path("consecutiveFailures").asInt());
                        assertTrue(tx.get("").path("nextAttemptAt").asLong() - tx.now() > 8000);
                        return null;
                    });
        }
    }

    @Test
    void pendingPreparationLeavesTheStartUnattempted() {
        var provider = mock(Executor.class);
        doThrow(new DurableException(DurableException.Code.UNAVAILABLE, "Preparing"))
                .when(provider)
                .prepareStart(request);
        try (var records = JdbcRecordStore.sqlite(directory.resolve("prepare.db"))) {
            var store = spy(new TransactionalExecutionStore(records));
            try (var worker = new WorkerRuntime(store, Map.of("remote", provider))) {
                worker.localExecutor().startExecution(request);
                assertEquals(
                        DurableException.Code.UNAVAILABLE,
                        assertThrows(DurableException.class, worker::tick).code());
                verify(store, never()).begin(any());
                verify(provider, never()).startExecution(request);
                assertEquals(ExecutionState.PENDING, store.query(request).state());
            }
        }
    }

    @Test
    void aReplacementWorkerCancelsTheHandleRecoveredAfterALostStartReply() throws Exception {
        Executor provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        when(provider.startExecution(request)).thenThrow(new IllegalStateException("lost reply"));
        when(provider.query(request, null))
                .thenReturn(
                        new ExecutionResult(
                                ExecutionState.RUNNING, "original-operation", null, null));
        when(provider.cancel(request, "original-operation"))
                .thenReturn(new ExecutionResult(ExecutionState.CANCELLED, null, null, null));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("recovered-cancel.db"))) {
            var store = new TransactionalExecutionStore(records);
            try (var first = new WorkerRuntime(store, Map.of("remote", provider))) {
                first.localExecutor().startExecution(request);
                first.tick();
                assertEquals(
                        ExecutionState.UNKNOWN, first.localExecutor().query(request, null).state());
            }
            store.cancel(request);
            try (var replacement = new WorkerRuntime(store, Map.of("remote", provider))) {
                replacement.tick();
                assertEquals(
                        ExecutionState.CANCELLED,
                        replacement.localExecutor().query(request, null).state());
                verify(provider).cancel(request, "original-operation");
                verify(provider, times(1)).startExecution(request);
            }
        }
    }

    @Test
    void onePoolRetainsEachResolvedProvidersRecoveryGuarantees() throws Exception {
        Executor sandbox = mock(Executor.class);
        Executor mcp = mock(Executor.class);
        when(sandbox.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        when(mcp.capabilities()).thenReturn(new Executor.Capabilities(false, false, false));
        when(sandbox.startExecution(any()))
                .thenThrow(new IllegalStateException("Lost start response"));
        when(mcp.startExecution(any())).thenThrow(new IllegalStateException("Lost start response"));
        when(sandbox.query(any(), any()))
                .thenReturn(
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "original",
                                DurableJson.value("done"),
                                null));
        var second =
                new ExecutionRequest(
                        "mcp-execution",
                        request.thread(),
                        request.turnId(),
                        new ToolCall("mcp-call", "remote", "mcp", DurableJson.value(Map.of())));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("resolved.db"));
                var worker =
                        new WorkerRuntime(
                                new TransactionalExecutionStore(records),
                                call -> call.call().name().equals("mcp") ? mcp : sandbox,
                                Duration.ofSeconds(5),
                                Duration.ofMillis(1),
                                1,
                                ignored -> {})) {
            worker.localExecutor().startExecution(request);
            worker.localExecutor().startExecution(second);
            worker.tick();
            pause(5);
            worker.tick();
            assertEquals(
                    ExecutionState.SUCCEEDED, worker.localExecutor().query(request, null).state());
            assertEquals(
                    ExecutionState.UNKNOWN, worker.localExecutor().query(second, null).state());
            verify(sandbox, times(1)).startExecution(any());
            verify(mcp, times(1)).startExecution(any());
            verify(mcp, never()).query(any(), any());
        }
    }

    @Test
    void terminalPublishesWithoutReadingDisplayOutput() throws Exception {
        var starts = new AtomicInteger();
        var failed = new AtomicBoolean();
        Executor provider =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(false, false, false, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        starts.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "original",
                                DurableJson.value("done"),
                                null);
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        throw new AssertionError("Frozen outcome must not be queried again");
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        throw new AssertionError();
                    }

                    public OutputPage output(ExecutionRequest request, long offset) {
                        if (!failed.getAndSet(true))
                            throw new IllegalStateException(
                                    "Output transport failed after terminal effect");
                        return new OutputPage(0, 3, "YWJj", 3, true, null);
                    }
                };
        try (var records = JdbcRecordStore.sqlite(directory.resolve("output.db"))) {
            var store = new TransactionalExecutionStore(records);
            try (var worker =
                    new WorkerRuntime(
                            store,
                            Map.of("remote", provider),
                            Duration.ofSeconds(5),
                            Duration.ofMillis(1),
                            1,
                            ignored -> {})) {
                worker.localExecutor().startExecution(request);
                worker.tick();
                assertTrue(worker.localExecutor().query(request, null).state().terminal());
                assertFalse(failed.get());
            }
            pause(5);
            try (var worker = new WorkerRuntime(store, Map.of("remote", provider))) {
                worker.tick();
                assertEquals(
                        ExecutionState.SUCCEEDED,
                        worker.localExecutor().query(request, null).state());
                assertEquals(1, starts.get());
                var key = store.keys(null, 1).get(0);
                var events = new ArrayList<ExecutionMessages.Event>();
                while (!store.pendingEvents(key, 1).isEmpty()) {
                    var event = store.pendingEvents(key, 1).get(0);
                    events.add(event);
                    store.published(List.of(event));
                }
                assertEquals(1, events.size());
                assertEquals(
                        ExecutionState.SUCCEEDED, events.get(events.size() - 1).result().state());
            }
        }
    }

    @Test
    void acknowledgementPrecedesDispatchAndReplacementQueriesOriginalOperation() throws Exception {
        Path file = directory.resolve("worker.db");
        var starts = new AtomicInteger();
        var queries = new AtomicInteger();
        Executor provider =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(false, true, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        starts.incrementAndGet();
                        throw new IllegalStateException("Response lost after remote acceptance");
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        queries.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "original",
                                DurableJson.value("output"),
                                null);
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        return query(request, handle);
                    }
                };
        var store = new TransactionalExecutionStore(JdbcRecordStore.sqlite(file));
        try (var worker =
                new WorkerRuntime(
                        store,
                        Map.of("remote", provider),
                        Duration.ofSeconds(5),
                        Duration.ofMillis(1),
                        1,
                        error -> {
                            throw new AssertionError(error);
                        })) {
            assertEquals(
                    ExecutionState.PENDING, worker.localExecutor().startExecution(request).state());
            assertEquals(0, starts.get());
            worker.tick();
            assertEquals(
                    ExecutionState.UNKNOWN, worker.localExecutor().query(request, null).state());
        }
        pause(5);
        try (var worker =
                new WorkerRuntime(
                        new TransactionalExecutionStore(JdbcRecordStore.sqlite(file)),
                        Map.of("remote", provider))) {
            assertEquals(
                    ExecutionState.UNKNOWN, worker.localExecutor().startExecution(request).state());
            worker.tick();
            assertEquals(
                    ExecutionState.SUCCEEDED, worker.localExecutor().query(request, null).state());
            assertEquals(1, starts.get());
            assertEquals(1, queries.get());
            worker.localExecutor().cancel(request, null);
            assertEquals(
                    ExecutionState.SUCCEEDED,
                    worker.localExecutor()
                            .query(request, null)
                            .state()); // Completed operation wins.
            var changed =
                    new ExecutionRequest(
                            request.executionId(),
                            request.thread(),
                            request.turnId(),
                            new ToolCall("call", "remote", "job", DurableJson.value("different")));
            assertThrows(
                    DurableException.class, () -> worker.localExecutor().startExecution(changed));
        }
    }

    @Test
    void replacementRecoversPreparedProviderAfterCrashBetweenBeginAndStart() {
        var file = directory.resolve("prepared-before-start.db");
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        var completed =
                new ExecutionResult(
                        ExecutionState.SUCCEEDED, "original", DurableJson.value("done"), null);
        when(provider.recoverPrepared(request, null)).thenReturn(Optional.of(completed));
        try (var records = JdbcRecordStore.sqlite(file)) {
            var store = new TransactionalExecutionStore(records);
            store.admit(request);
            var old = store.claim(request, "old", Duration.ofSeconds(30)).orElseThrow();
            provider.prepareStart(request);
            store.begin(old);
            // Expire the original owner's claim at the persisted dispatch boundary.
            store.release(old, Duration.ZERO);
        }
        try (var records = JdbcRecordStore.sqlite(file);
                var replacement =
                        new WorkerRuntime(
                                new TransactionalExecutionStore(records),
                                Map.of("remote", provider))) {
            replacement.tick();
            assertEquals(
                    ExecutionState.SUCCEEDED,
                    replacement.localExecutor().query(request, null).state());
            verify(provider).recoverPrepared(request, null);
            verify(provider, never()).startExecution(any());
        }
    }

    @Test
    void cancellationBeforeDispatchNeverCallsProvider() {
        var store =
                new TransactionalExecutionStore(
                        JdbcRecordStore.sqlite(directory.resolve("cancel.db")));
        try (var worker = new WorkerRuntime(store, Map.of())) {
            worker.localExecutor().startExecution(request);
            assertEquals(
                    ExecutionState.CANCELLED, worker.localExecutor().cancel(request, null).state());
            worker.tick();
            assertEquals(
                    ExecutionState.CANCELLED, worker.localExecutor().query(request, null).state());
        }
    }

    @Test
    void cancellationBetweenClaimAndFirstIntentExitsWithoutStartingOrWatching() throws Exception {
        var authorizing = new CountDownLatch(1);
        var allow = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, true, true));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("cancel-during-claim.db"))) {
            var store = spy(new TransactionalExecutionStore(records));
            doAnswer(
                            call -> {
                                call.callRealMethod();
                                released.countDown();
                                return null;
                            })
                    .when(store)
                    .release(any(), any());
            try (var worker =
                    WorkerRuntime.builder()
                            .executionStore(store)
                            .executor("remote", provider)
                            .authorizeStart(
                                    ignored -> {
                                        authorizing.countDown();
                                        try {
                                            assertTrue(allow.await(10, TimeUnit.SECONDS));
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                            throw new AssertionError(e);
                                        }
                                        return Optional.empty();
                                    })
                            .build()) {
                worker.localExecutor().startExecution(request);
                worker.start();
                try {
                    assertTrue(authorizing.await(5, TimeUnit.SECONDS));
                    assertEquals(
                            ExecutionState.CANCELLED,
                            worker.localExecutor().cancel(request, null).state());
                } finally {
                    allow.countDown();
                }
                assertTrue(released.await(5, TimeUnit.SECONDS));
                verify(provider, never()).startExecution(any());
                verify(provider, never()).query(any(), any());
                verify(provider, never()).cancel(any(), any());
            }
        }
    }

    @Test
    void staleWorkerCannotPublishResult() throws Exception {
        var file = directory.resolve("fence.db");
        try (var first = JdbcRecordStore.sqlite(file);
                var second = JdbcRecordStore.sqlite(file)) {
            var store = new TransactionalExecutionStore(first);
            var replacement = new TransactionalExecutionStore(second);
            store.admit(request);
            var old = store.claim(request, "old", Duration.ofSeconds(30)).orElseThrow();
            store.begin(old);
            assertTrue(replacement.claim(request, "new", Duration.ofSeconds(30)).isEmpty());
            // Release and re-claim to fence the old worker without depending on wall-clock expiry.
            store.release(old, Duration.ZERO);
            var current = replacement.claim(request, "new", Duration.ofSeconds(30)).orElseThrow();
            assertTrue(replacement.begin(current).attempted());
            var confirmed =
                    new ExecutionResult(
                            ExecutionState.SUCCEEDED,
                            request.executionId(),
                            DurableJson.value("verified"),
                            null);
            replacement.update(current, confirmed);
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(
                                    DurableException.class,
                                    () -> store.update(old, ExecutionResult.unknown("late return")))
                            .code());
            assertEquals(confirmed, store.query(request));
        }
    }

    @Test
    void missingProviderDoesNotRecordAnExternalDispatchAttempt() throws Exception {
        var store =
                new TransactionalExecutionStore(
                        JdbcRecordStore.sqlite(directory.resolve("configuration.db")));
        try (var worker =
                new WorkerRuntime(
                        store,
                        Map.of(),
                        Duration.ofSeconds(5),
                        Duration.ofMillis(1),
                        1,
                        error -> {})) {
            worker.localExecutor().startExecution(request);
            assertEquals(
                    DurableException.Code.INCOMPATIBLE,
                    assertThrows(DurableException.class, worker::tick).code());
        }
        pause(5);
        var work =
                store.claim(store.keys(null, 1).get(0), "replacement", Duration.ofSeconds(1))
                        .orElseThrow();
        assertFalse(work.attempted());
        assertEquals(ExecutionState.PENDING, work.result().state());
    }

    /**
     * Sleeps through a stale interrupt instead of failing the test. {@link WorkerRuntime} may
     * interrupt the thread a tick runs on when a lease renewal fails, and that thread is the test
     * thread for manual {@code tick()} calls (#4255: the settlement pause between two workers died
     * with "Interrupted sleep interrupted" on a loaded -T1C runner). Mirrors the {@code pause()}
     * fix #4176 applied to ProcessRecoveryTest for the same signature.
     */
    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException wakeup) {
            Thread.interrupted();
        }
    }
}
