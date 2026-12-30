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

package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableTypes.Lifecycle;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPage;
import io.agentscope.durable.DurableTypes.SessionQuery;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ThreadView;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** Observation semantics of awaited Turns: transient polls must not fail still-running work. */
class DurableRuntimeTest {
    private final SessionKey key = new SessionKey("tenant", "session");
    private final ThreadKey thread = new ThreadKey(key, "main");
    private final ThreadSpec definition =
            new ThreadSpec(thread, new DurableTypes.ThreadBinding("agent", "v1", "1"));

    @Test
    void backendDefaultsNeverWidenAQueryOrChangeItsDirection() {
        var backend = mock(SessionBackend.class, CALLS_REAL_METHODS);
        var page = new SessionPage(List.of(), "next");
        when(backend.listSessions("tenant", "after", 10)).thenReturn(page);
        assertEquals(page, backend.listSessions(new SessionQuery("tenant", null, "after", 10)));
        var scoped = new SessionQuery("tenant", "alice", "after", 10);
        assertEquals(
                DurableException.Code.INCOMPATIBLE,
                assertThrows(DurableException.class, () -> backend.listSessions(scoped)).code());
        assertEquals(
                DurableException.Code.INCOMPATIBLE,
                assertThrows(DurableException.class, () -> backend.turnsBefore(key, null, 10))
                        .code());
        assertEquals(
                DurableException.Code.INCOMPATIBLE,
                assertThrows(DurableException.class, () -> backend.turnsBefore(thread, null, 10))
                        .code());
    }

    @Test
    void awaitSurvivesATransientPollFailureAndCompletesWhenTheTurnSucceeds() throws Exception {
        var backend = backend();
        when(backend.turn(thread, "turn-1"))
                .thenReturn(running())
                .thenThrow(
                        new DurableException(
                                DurableException.Code.UNAVAILABLE, "Store unavailable"))
                .thenReturn(running())
                .thenReturn(succeeded());
        try (var runtime = runtime(backend)) {
            var session = runtime.createSession(key, "agent");
            var view =
                    session.call("r1", DurableMessages.Input.text("input"), Duration.ofSeconds(10))
                            .toCompletableFuture()
                            .get(10, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, view.status());
        }
    }

    @Test
    void awaitTimesOutInsteadOfFailingWhenPollsKeepFailingUntilTheDeadline() {
        var backend = backend();
        when(backend.turn(thread, "turn-1"))
                .thenThrow(
                        new DurableException(
                                DurableException.Code.UNAVAILABLE, "Store unavailable"));
        try (var runtime = runtime(backend)) {
            var session = runtime.createSession(key, "agent");
            var future =
                    session.submit("r1", "input")
                            .await(Duration.ofMillis(200))
                            .toCompletableFuture();
            var error =
                    assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, error.getCause());
            assertTrue(error.getCause().getMessage().contains("turn-1"));
        }
    }

    @Test
    void awaitTimesOutWhileAnObservationIsBlocked() throws Exception {
        var backend = backend();
        var pollEntered = new CountDownLatch(1);
        var unblockPoll = new CountDownLatch(1);
        when(backend.turn(thread, "turn-1"))
                .thenAnswer(
                        invocation -> {
                            pollEntered.countDown();
                            if (!unblockPoll.await(8, TimeUnit.SECONDS)) {
                                throw new AssertionError("Test did not release the backend poll");
                            }
                            return succeeded();
                        });
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .definition("agent", "v1", "1")
                        .observerParallelism(1)
                        .build()) {
            var turn = runtime.createSession(key, "agent").submit("r1", "input");
            try {
                var future = turn.await(Duration.ofMillis(500)).toCompletableFuture();
                assertTrue(pollEntered.await(2, TimeUnit.SECONDS));
                var error =
                        assertThrows(
                                ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
                assertInstanceOf(TimeoutException.class, error.getCause());
                assertTrue(error.getCause().getMessage().contains("turn-1"));
            } finally {
                unblockPoll.countDown();
            }
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
        }
    }

    @Test
    void awaitTimeoutIsIndependentOfAnEarlierTimeoutCallback() throws Exception {
        var backend = backend();
        when(backend.turn(thread, "turn-1")).thenReturn(running());
        var callbackEntered = new CountDownLatch(1);
        var unblockCallback = new CountDownLatch(1);
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .definition("agent", "v1", "1")
                        .observerParallelism(1)
                        .build()) {
            var turn = runtime.createSession(key, "agent").submit("r1", "input");
            try {
                var first = turn.await(Duration.ofSeconds(1)).toCompletableFuture();
                var callback =
                        first.whenComplete(
                                (view, failure) -> {
                                    callbackEntered.countDown();
                                    try {
                                        if (!unblockCallback.await(8, TimeUnit.SECONDS)) {
                                            throw new AssertionError(
                                                    "Test did not release callback");
                                        }
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        throw new AssertionError(interrupted);
                                    }
                                });
                assertTrue(callbackEntered.await(5, TimeUnit.SECONDS));
                var second = turn.await(Duration.ofMillis(250)).toCompletableFuture();
                var error =
                        assertThrows(
                                ExecutionException.class, () -> second.get(3, TimeUnit.SECONDS));
                assertInstanceOf(TimeoutException.class, error.getCause());
                assertTrue(error.getCause().getMessage().contains("turn-1"));
                assertFalse(callback.isDone(), "The first callback must still be blocked");
            } finally {
                unblockCallback.countDown();
            }
        }
    }

    /** Minimal Backend whose user operations answer with schema-valid canned views. */
    private SessionBackend backend() {
        var backend = mock(SessionBackend.class);
        when(backend.wakeups()).thenReturn(Wakeups.none());
        var view = new SessionView(key, "main", Lifecycle.OPEN, null);
        when(backend.create(any())).thenReturn(view);
        when(backend.session(key)).thenReturn(view);
        when(backend.thread(thread)).thenReturn(new ThreadView(definition, Lifecycle.OPEN));
        when(backend.submit(eq(thread), eq("r1"), any()))
                .thenReturn(new TurnReceipt(thread, "r1", "turn-1"));
        return backend;
    }

    private DurableRuntime runtime(SessionBackend backend) {
        return DurableRuntime.builder()
                .backend(backend)
                .definition("agent", "v1", "1")
                .observationInterval(Duration.ofMillis(10))
                .build();
    }

    private TurnView running() {
        return new TurnView(
                thread,
                "turn-1",
                TurnStatus.RUNNING,
                1,
                1,
                "msg-1",
                false,
                null,
                null,
                null,
                null,
                null);
    }

    private TurnView succeeded() {
        return new TurnView(
                thread,
                "turn-1",
                TurnStatus.SUCCEEDED,
                2,
                1,
                "msg-1",
                false,
                DurableJson.value(null),
                null,
                null,
                null,
                null);
    }
}
