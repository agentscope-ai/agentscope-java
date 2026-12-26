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
package io.agentscope.extensions.drift;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import io.agentscope.extensions.drift.DriftSnapshot.Label;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class SessionDriftMeterTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final Agent agent = agent("agent");
    private final RuntimeContext context = context("user", "session", "main");
    private final ThreadKey key = new ThreadKey("user", "agent", "session", "main");

    @Test
    void filtersInputAndCopiesBoundedTextWithoutMutatingMessages() throws Exception {
        List<String> embedded = new CopyOnWriteArrayList<>();
        EmbeddingModel provider =
                provider(
                        text -> {
                            embedded.add(text);
                            return Mono.just(response());
                        });
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider)
                        .config(config(8, 4, 8, Duration.ofSeconds(2)))
                        .build()) {
            List<Msg> messages =
                    new ArrayList<>(
                            List.of(
                                    message(MsgRole.ASSISTANT, "assistant"),
                                    message(MsgRole.TOOL, "tool"),
                                    Msg.builder()
                                            .role(MsgRole.USER)
                                            .content(TextBlock.builder().text("notice").build())
                                            .metadata(Map.of("synthetic", true))
                                            .build(),
                                    new UserMessage("  "),
                                    new UserMessage("abcd"),
                                    new UserMessage("efghijkl")));
            List<Msg> original = List.copyOf(messages);
            meter.onAgentStateReady(agent, context, null, messages);
            DriftSnapshot snapshot = completed(meter, key, 1);
            assertEquals(original, messages);
            assertEquals(List.of("abcd\ne"), embedded);
            assertTrue(snapshot.turns().get(0).truncated());
            assertEquals(1, snapshot.submittedTurns());
            assertEquals(Set.of(ExtensionPoint.ON_AGENT_STATE_READY), meter.activePoints());
            assertEquals(0, meter.order());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.turns().clear());
            String handoff = meter.handoff(key);
            assertTrue(handoff.contains("abcd\ne"));
            assertFalse(handoff.contains("assistant"));
            meter.onAgentStateReady(agent, context, null, List.of(new UserMessage(" ")));
            assertEquals(1, meter.snapshot(key).orElseThrow().submittedTurns());
        }
    }

    @Test
    void captureStopsAtScanBudgetAndPreservesSurrogatePairs() throws Exception {
        List<String> embedded = new CopyOnWriteArrayList<>();
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                provider(
                                        text -> {
                                            embedded.add(text);
                                            return Mono.just(response());
                                        }))
                        .config(config(8, 4, 8, Duration.ofSeconds(2)))
                        .build()) {
            submit(meter, " ".repeat(100_000) + "outside-budget");
            assertTrue(meter.snapshot(key).isEmpty());
            assertTrue(embedded.isEmpty());
            submit(meter, "1234567😀tail");
            DriftSnapshot snapshot = completed(meter, key, 1);
            assertEquals(List.of("1234567"), embedded);
            assertTrue(snapshot.turns().get(0).truncated());
        }
    }

    @Test
    void clearedProviderWorkCannotStartWhileWaitingForExecutor() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> embedded = new CopyOnWriteArrayList<>();
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                provider(
                                        text -> {
                                            embedded.add(text);
                                            if (text.equals("blocked")) {
                                                started.countDown();
                                                // 模拟无法响应取消的同步 provider，单独控制退出。
                                                boolean done = false;
                                                while (!done) {
                                                    try {
                                                        done = release.await(5, TimeUnit.SECONDS);
                                                    } catch (InterruptedException ignored) {
                                                        /* 等待显式释放 */
                                                    }
                                                }
                                            }
                                            return Mono.just(response());
                                        }))
                        .config(config(8, 8, 100, Duration.ofMillis(100)))
                        .build()) {
            submit(meter, "blocked");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            completed(meter, key, 1);
            submit(meter, "cleared");
            meter.clear(key);
            release.countDown();
            submit(meter, "fresh");
            completed(meter, key, 1);
            assertEquals(List.of("blocked", "fresh"), embedded);
        } finally {
            release.countDown();
        }
    }

    @Test
    void isolatesAllFourIdentityComponentsAndSupportsClear() throws Exception {
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider(text -> Mono.just(response())))
                        .build()) {
            List<ThreadKey> keys =
                    List.of(
                            key,
                            new ThreadKey("other", "agent", "session", "main"),
                            new ThreadKey("user", "other", "session", "main"),
                            new ThreadKey("user", "agent", "other", "main"),
                            new ThreadKey("user", "agent", "session", "other"));
            for (ThreadKey identity : keys) {
                submit(
                        meter,
                        agent(identity.agentId()),
                        context(identity.userId(), identity.sessionId(), identity.threadId()),
                        "text");
            }
            for (ThreadKey identity : keys)
                assertEquals(1, completed(meter, identity, 1).processedTurns());
            meter.clear(key);
            assertTrue(meter.snapshot(key).isEmpty());
            assertNotNull(meter.snapshot(keys.get(1)).orElseThrow());
        }
    }

    @Test
    void providerFailuresEmptyTimeoutAndInvalidVectorsAreUnavailableAndRecoverable()
            throws Exception {
        EmbeddingModel provider =
                provider(
                        text ->
                                switch (text) {
                                    case "throw" -> throw new IllegalStateException("sync");
                                    case "error" -> Mono.error(new IllegalStateException("async"));
                                    case "empty" -> Mono.empty();
                                    case "timeout" -> Mono.never();
                                    case "zero" ->
                                            Mono.just(
                                                    new EmbeddingResponse(
                                                            new double[] {0, 0}, null));
                                    case "nan" ->
                                            Mono.just(
                                                    new EmbeddingResponse(
                                                            new double[] {Double.NaN, 1}, null));
                                    case "dimensions" ->
                                            Mono.just(
                                                    new EmbeddingResponse(
                                                            new double[] {1, 0, 0}, null));
                                    default -> Mono.just(response());
                                });
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider)
                        .config(config(8, 8, 100, Duration.ofMillis(100)))
                        .build()) {
            submit(meter, "ok");
            completed(meter, key, 1);
            int sequence = 1;
            for (String text :
                    List.of("throw", "error", "empty", "timeout", "zero", "nan", "dimensions")) {
                submit(meter, text);
                DriftSnapshot snapshot = completed(meter, key, ++sequence);
                assertEquals(Label.UNAVAILABLE, snapshot.label(), text);
                assertNull(snapshot.deviation(), text);
                assertNull(snapshot.continuity(), text);
                assertEquals(sequence - 1, snapshot.failedTurns());
            }
            submit(meter, "ok");
            assertEquals(Label.DEEP, completed(meter, key, ++sequence).label());
        }
    }

    @Test
    void saturationPreservesAcceptedFifoAndCountsTrailingGaps() throws Exception {
        Sinks.One<EmbeddingResponse> first = Sinks.one();
        CountDownLatch started = new CountDownLatch(1);
        List<String> embedded = new CopyOnWriteArrayList<>();
        EmbeddingModel provider =
                provider(
                        text -> {
                            embedded.add(text);
                            if (text.equals("first")) {
                                started.countDown();
                                return first.asMono();
                            }
                            return Mono.just(response());
                        });
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider)
                        .config(config(8, 1, 100, Duration.ofSeconds(5)))
                        .build()) {
            submit(meter, "first");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            submit(meter, "second");
            for (int i = 0; i < 100; i++) submit(meter, "dropped");
            DriftSnapshot saturated = meter.snapshot(key).orElseThrow();
            assertEquals(100, saturated.droppedTurns());
            assertEquals(Label.UNAVAILABLE, saturated.label());
            first.tryEmitValue(response());
            DriftSnapshot completed = completed(meter, key, 102);
            assertEquals(List.of("first", "second"), embedded);
            assertEquals(32, completed.turns().size());
            assertEquals(Label.UNAVAILABLE, completed.label());
            assertEquals(0, completed.failedTurns());
            submit(meter, "recovered");
            assertEquals(Label.DEEP, completed(meter, key, 103).label());
        }
    }

    @Test
    void clearingQueuedKeyPreservesOtherKeysAndGlobalFifo() throws Exception {
        Sinks.One<EmbeddingResponse> first = Sinks.one();
        CountDownLatch started = new CountDownLatch(1);
        List<String> embedded = new CopyOnWriteArrayList<>();
        RuntimeContext second = context("user", "second", "main");
        RuntimeContext third = context("user", "third", "main");
        ThreadKey secondKey = new ThreadKey("user", "agent", "second", "main");
        ThreadKey thirdKey = new ThreadKey("user", "agent", "third", "main");
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                provider(
                                        text -> {
                                            embedded.add(text);
                                            if (text.equals("first")) {
                                                started.countDown();
                                                return first.asMono();
                                            }
                                            return Mono.just(response());
                                        }))
                        .config(config(3, 2, 100, Duration.ofSeconds(5)))
                        .build()) {
            submit(meter, "first");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            submit(meter, agent, second, "removed");
            submit(meter, agent, third, "third");
            meter.clear(secondKey);
            assertTrue(meter.snapshot(secondKey).isEmpty());
            submit(meter, agent, second, "fresh-second");
            first.tryEmitValue(response());
            for (ThreadKey identity : List.of(key, thirdKey, secondKey)) {
                DriftSnapshot snapshot = completed(meter, identity, 1);
                assertEquals(1, snapshot.submittedTurns());
                assertEquals(0, snapshot.droppedTurns());
                assertEquals(0, snapshot.failedTurns());
            }
            assertEquals(List.of("first", "third", "fresh-second"), embedded);
            assertEquals(
                    "fresh-second", meter.snapshot(secondKey).orElseThrow().turns().get(0).text());
        }
    }

    @Test
    void slowAndThrowingListenersDoNotBlockAnalysisAndRemainBounded() throws Exception {
        CountDownLatch listenerStarted = new CountDownLatch(1);
        CountDownLatch releaseListener = new CountDownLatch(1);
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider(text -> Mono.just(response())))
                        .config(config(8, 8, 100, Duration.ofSeconds(2)))
                        .listener(
                                snapshot -> {
                                    listenerStarted.countDown();
                                    try {
                                        releaseListener.await(5, TimeUnit.SECONDS);
                                    } catch (InterruptedException error) {
                                        Thread.currentThread().interrupt();
                                    }
                                    throw new IllegalStateException("listener");
                                })
                        .build()) {
            submit(meter, "first");
            completed(meter, key, 1);
            assertTrue(listenerStarted.await(5, TimeUnit.SECONDS));
            for (int sequence = 2; sequence <= 8; sequence++) {
                submit(meter, "next");
                completed(meter, key, sequence);
            }
            assertTrue(meter.snapshot(key).orElseThrow().droppedNotifications() > 0);
            assertEquals(Label.DEEP, meter.snapshot(key).orElseThrow().label());
            releaseListener.countDown();
            await(() -> meter.snapshot(key).orElseThrow().listenerFailures() > 0);
        } finally {
            releaseListener.countDown();
        }
    }

    @Test
    void clearAndEvictionInvalidateOldWorkAndNotifications() throws Exception {
        Sinks.One<EmbeddingResponse> oldResult = Sinks.one();
        CountDownLatch started = new CountDownLatch(1);
        List<DriftSnapshot> notices = new CopyOnWriteArrayList<>();
        EmbeddingModel provider =
                provider(
                        text -> {
                            if (text.equals("old")) {
                                started.countDown();
                                return oldResult.asMono();
                            }
                            return Mono.just(response());
                        });
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(provider)
                        .config(config(1, 8, 100, Duration.ofSeconds(5)))
                        .listener(notices::add)
                        .build()) {
            submit(meter, "old");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            submit(meter, "queued-old");
            meter.clear(key);
            submit(meter, "new");
            oldResult.tryEmitValue(response());
            DriftSnapshot current = completed(meter, key, 1);
            assertEquals("new", current.turns().get(0).text());
            assertEquals(1, current.submittedTurns());
            RuntimeContext other = context("user", "other", "main");
            ThreadKey otherKey = new ThreadKey("user", "agent", "other", "main");
            submit(meter, agent, other, "other");
            completed(meter, otherKey, 1);
            assertTrue(meter.snapshot(key).isEmpty());
            assertTrue(
                    notices.stream()
                            .flatMap(s -> s.turns().stream())
                            .noneMatch(
                                    t -> t.text().equals("old") || t.text().equals("queued-old")));
        }
    }

    @Test
    void handoffMarksRootedTurnsAndRemainsBoundedWhileSnapshotsStayImmutable() throws Exception {
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                provider(
                                        text ->
                                                Mono.just(
                                                        new EmbeddingResponse(
                                                                text.equals("baseline")
                                                                        ? new double[] {1, 0}
                                                                        : new double[] {0, 1},
                                                                null))))
                        .build()) {
            submit(meter, "baseline");
            completed(meter, key, 1);
            submit(meter, "candidate");
            DriftSnapshot pending = completed(meter, key, 2);
            for (int i = 3; i <= 5; i++) {
                submit(meter, "support-" + i);
                completed(meter, key, i);
            }
            assertTrue(meter.handoff(key).contains("## 输入 2 (rooted)"));
            assertEquals(DriftSnapshot.Transition.PENDING, pending.turns().get(1).transition());
            assertThrows(UnsupportedOperationException.class, () -> pending.turns().clear());
            for (int i = 6; i <= 35; i++) {
                submit(meter, "recent-" + i);
                completed(meter, key, i);
            }
            String handoff = meter.handoff(key);
            assertFalse(handoff.contains("baseline"));
            assertFalse(handoff.contains("candidate"));
            assertTrue(handoff.contains("recent-35"));
            assertEquals(32, meter.snapshot(key).orElseThrow().turns().size());
            meter.clear(key);
            assertFalse(meter.handoff(key).contains("recent-35"));
        }
    }

    @Test
    void slowCancellationDoesNotBlockEvictionClearCloseOrSnapshots() throws Exception {
        for (String operation : List.of("evict", "clear", "close")) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch cancelling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            SessionDriftMeter meter =
                    SessionDriftMeter.builder()
                            .config(config(1, 8, 100, Duration.ofSeconds(5)))
                            .embeddingModel(
                                    provider(
                                            text ->
                                                    text.equals("blocked")
                                                            ? Mono.<EmbeddingResponse>never()
                                                                    .doOnRequest(
                                                                            n ->
                                                                                    started
                                                                                            .countDown())
                                                                    .doOnCancel(
                                                                            () -> {
                                                                                cancelling
                                                                                        .countDown();
                                                                                boolean done =
                                                                                        false;
                                                                                while (!done) {
                                                                                    try {
                                                                                        done =
                                                                                                release
                                                                                                        .await(
                                                                                                                5,
                                                                                                                TimeUnit
                                                                                                                        .SECONDS);
                                                                                    } catch (
                                                                                            InterruptedException
                                                                                                    ignored) {
                                                                                        /* 模拟不配合中断的 provider 清理 */
                                                                                    }
                                                                                }
                                                                            })
                                                            : Mono.just(response())))
                            .build();
            try {
                submit(meter, "blocked");
                assertTrue(started.await(5, TimeUnit.SECONDS));
                CompletableFuture.runAsync(
                                () -> {
                                    switch (operation) {
                                        case "evict" ->
                                                submit(
                                                        meter,
                                                        agent,
                                                        context("user", "other", "main"),
                                                        "new");
                                        case "clear" -> meter.clear(key);
                                        case "close" -> meter.close();
                                        default -> throw new AssertionError(operation);
                                    }
                                })
                        .get(2, TimeUnit.SECONDS);
                assertTrue(cancelling.await(5, TimeUnit.SECONDS));
                assertTrue(
                        CompletableFuture.supplyAsync(() -> meter.snapshot(key).isEmpty())
                                .get(2, TimeUnit.SECONDS));
                release.countDown();
                if (!operation.equals("close")) {
                    meter.clear(new ThreadKey("user", "agent", "other", "main"));
                    submit(meter, "recovered");
                    assertEquals("recovered", completed(meter, key, 1).turns().get(0).text());
                }
            } finally {
                release.countDown();
                meter.close();
            }
        }
    }

    @Test
    void closeCancelsInflightWorkAndRejectsFurtherSubmissions() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                provider(
                                        text -> {
                                            calls.incrementAndGet();
                                            started.countDown();
                                            return Mono.<EmbeddingResponse>never()
                                                    .doOnCancel(cancelled::countDown);
                                        }))
                        .build();
        try {
            submit(meter, "first");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            meter.close();
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            submit(meter, "ignored");
            assertTrue(meter.snapshot(key).isEmpty());
            assertEquals(1, calls.get());
            meter.close();
        } finally {
            meter.close();
        }
    }

    private void submit(SessionDriftMeter meter, String text) {
        submit(meter, agent, context, text);
    }

    private static void submit(
            SessionDriftMeter meter, Agent agent, RuntimeContext ctx, String text) {
        meter.onAgentStateReady(agent, ctx, null, List.of(new UserMessage(text)));
    }

    private static DriftSnapshot completed(SessionDriftMeter meter, ThreadKey key, long sequence)
            throws Exception {
        await(() -> meter.snapshot(key).map(s -> s.processedTurns() >= sequence).orElse(false));
        return meter.snapshot(key).orElseThrow();
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline)
            TimeUnit.MILLISECONDS.sleep(5);
        assertTrue(condition.getAsBoolean(), "Timed out waiting for observation");
    }

    private static Agent agent(String id) {
        Agent agent = mock(Agent.class);
        when(agent.getAgentId()).thenReturn(id);
        return agent;
    }

    private static RuntimeContext context(String user, String session, String thread) {
        return RuntimeContext.builder().userId(user).sessionId(session).threadId(thread).build();
    }

    private static Msg message(MsgRole role, String text) {
        return Msg.builder().role(role).content(TextBlock.builder().text(text).build()).build();
    }

    private static EmbeddingResponse response() {
        return new EmbeddingResponse(new double[] {1, 0}, null);
    }

    static EmbeddingModel provider(Function<String, Mono<EmbeddingResponse>> embed) {
        return new EmbeddingModel() {
            @Override
            public Mono<EmbeddingResponse> embed(ContentBlock block) {
                return embed.apply(((TextBlock) block).getText());
            }

            @Override
            public String getModelName() {
                return "offline";
            }

            @Override
            public int getDimensions() {
                return 2;
            }
        };
    }

    private static DriftConfig config(int sessions, int queue, int text, Duration timeout) {
        return new DriftConfig(
                32, 3, 2, .2, .25, .35, .2, .35, .5, timeout, sessions, queue, text, 8, 1);
    }
}
