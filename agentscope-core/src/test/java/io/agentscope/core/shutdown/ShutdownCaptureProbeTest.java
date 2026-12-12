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
package io.agentscope.core.shutdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ShutdownCaptureProbeTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void timedShutdownRecordsIdentityAndRestoredCallDoesNotDropNewInput(boolean same)
            throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var persisted = new CompletableFuture<byte[]>();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var first =
                new MockModel("unused") {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> msgs, List<ToolSchema> tools, GenerateOptions opts) {
                        return Flux.defer(
                                () -> {
                                    reached.complete(null);
                                    return Flux.never();
                                });
                    }
                };
        var runtime =
                RuntimeContext.builder().userId("local-owner").sessionId("local-session").build();
        var old = ReActAgent.builder().name("probe").model(first).build();
        mgr.bindStateSaver(
                old,
                state -> {
                    try {
                        persisted.complete(mapper.writeValueAsBytes(state));
                    } catch (Exception err) {
                        persisted.completeExceptionally(err);
                    }
                });
        var task =
                old.call(List.of(input("request-first", "FIRST")), runtime)
                        .subscribe(x -> {}, x -> {});
        try {
            reached.get(6, TimeUnit.SECONDS);
            assertTrue(mgr.performGracefulShutdown());
            var snapshot = mapper.readValue(persisted.get(6, TimeUnit.SECONDS), AgentState.class);
            assertEquals(List.of("request-first"), snapshot.getShutdownInputMessageIds());
            assertTrue(snapshot.isShutdownInterrupted());
            assertEquals(
                    List.of("FIRST"),
                    snapshot.getContext().stream()
                            .filter(x -> x.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
            task.dispose();
            mgr.resetForTesting();
            var store = new InMemoryAgentStateStore();
            store.save("local-owner", "local-session", "agent_state", snapshot);
            var next = new MockModel("OK");
            var replacement =
                    ReActAgent.builder().name("probe").stateStore(store).model(next).build();
            var restored =
                    RuntimeContext.builder()
                            .userId("local-owner")
                            .sessionId("local-session")
                            .build();
            assertNotNull(
                    replacement
                            .call(
                                    List.of(
                                            same
                                                    ? input("request-first", "FIRST")
                                                    : input("request-second", "SECOND")),
                                    restored)
                            .block(Duration.ofSeconds(6)));
            var seen =
                    next.getLastMessages().stream()
                            .filter(x -> x.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList();
            System.out.printf("actual timed shutdown, duplicate=%s, model input=%s%n", same, seen);
            assertEquals(same ? List.of("FIRST") : List.of("FIRST", "SECOND"), seen);
            replacement.close();
        } finally {
            task.dispose();
            old.close();
            mgr.resetForTesting();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " \t"})
    void restoredCheckpointWithoutReliableInputIdsKeepsNewInput(String savedId, @TempDir Path dir) {
        String user = "owner";
        String session = "recovery";
        String inputId = savedId == null ? "new-input" : savedId;
        Msg savedInput = input(savedId == null ? "old-input" : savedId, "FIRST");
        var store = new JsonFileAgentStateStore(dir);
        store.save(
                user,
                session,
                "agent_state",
                AgentState.builder()
                        .sessionId(session)
                        .addMessage(savedInput)
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(savedId == null ? null : List.of(savedId))
                        .build());

        var model = new MockModel("OK");
        try (var agent =
                ReActAgent.builder()
                        .name("probe")
                        .stateStore(new JsonFileAgentStateStore(dir))
                        .model(model)
                        .build()) {
            var context = RuntimeContext.builder().userId(user).sessionId(session).build();
            assertNotNull(
                    agent.call(List.of(input(inputId, "SECOND")), context)
                            .block(Duration.ofSeconds(6)));
            assertEquals(
                    List.of("FIRST", "SECOND"),
                    model.getLastMessages().stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
            var restored = agent.getAgentState(user, session);
            assertFalse(restored.isShutdownInterrupted());
            assertNull(restored.getShutdownInputMessageIds());
        }
    }

    @Test
    void interruptedBeforeHookCompletesDoesNotDropNextInput() throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var persisted = new CompletableFuture<byte[]>();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var runtime =
                RuntimeContext.builder().userId("local-owner").sessionId("hook-session").build();
        var original =
                ReActAgent.builder()
                        .name("probe")
                        .model(new MockModel("unused"))
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (!(event instanceof PreCallEvent))
                                            return Mono.just(event);
                                        return Mono.defer(
                                                () -> {
                                                    reached.complete(null);
                                                    return Mono.never();
                                                });
                                    }
                                })
                        .build();
        mgr.bindStateSaver(
                original,
                state -> {
                    try {
                        persisted.complete(mapper.writeValueAsBytes(state));
                    } catch (Exception err) {
                        persisted.completeExceptionally(err);
                    }
                });
        var task =
                original.call(List.of(input("never-applied", "ORIGINAL")), runtime)
                        .subscribe(x -> {}, x -> {});
        try {
            reached.get(6, TimeUnit.SECONDS);
            assertTrue(mgr.performGracefulShutdown());
            var snapshot = mapper.readValue(persisted.get(6, TimeUnit.SECONDS), AgentState.class);
            assertTrue(snapshot.isShutdownInterrupted());
            assertTrue(snapshot.getContext().stream().noneMatch(m -> m.getRole() == MsgRole.USER));
            task.dispose();
            mgr.resetForTesting();
            var store = new InMemoryAgentStateStore();
            store.save("local-owner", "hook-session", "agent_state", snapshot);
            var next = new MockModel("OK");
            try (var replacement =
                    ReActAgent.builder().name("probe").stateStore(store).model(next).build()) {
                var restored =
                        RuntimeContext.builder()
                                .userId("local-owner")
                                .sessionId("hook-session")
                                .build();
                assertNotNull(
                        replacement
                                .call(List.of(input("new", "NEW")), restored)
                                .block(Duration.ofSeconds(6)));
                assertEquals(
                        List.of("NEW"),
                        next.getLastMessages().stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .map(Msg::getTextContent)
                                .toList());
            }
        } finally {
            task.dispose();
            original.close();
            mgr.resetForTesting();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void timedShutdownRecordsIdentityThroughNativeJournalWithoutStandaloneSaver(boolean same)
            throws Exception {
        var mgr = GracefulShutdownManager.getInstance();
        mgr.resetForTesting();
        mgr.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var sourceModel =
                new MockModel("unused") {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> msgs, List<ToolSchema> tools, GenerateOptions opts) {
                        return Flux.defer(
                                () -> {
                                    reached.complete(null);
                                    return Flux.never();
                                });
                    }
                };
        var store = new InMemoryThreadJournalStore();
        var runtime = RuntimeContext.builder().userId("owner").sessionId("native-session").build();
        var scopedState = new CompletableFuture<AgentState>();
        var capture =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreCallEvent pre)
                            scopedState.complete(pre.getRuntimeContext().getAgentState());
                        return Mono.just(event);
                    }
                };
        try (var original =
                ReActAgent.builder()
                        .name("journal-probe")
                        .model(sourceModel)
                        .threadJournalStore(store)
                        .hook(capture)
                        .build()) {
            var task =
                    original.call(List.of(input("native-original", "ORIGINAL")), runtime)
                            .subscribe(x -> {}, x -> {});
            try {
                reached.get(6, TimeUnit.SECONDS);
                assertTrue(mgr.performGracefulShutdown());
                var boundState = scopedState.get(6, TimeUnit.SECONDS);
                assertNotNull(boundState);
                await(() -> boundState.isShutdownInterrupted());
                task.dispose();
                var nextRuntime =
                        RuntimeContext.builder()
                                .userId("owner")
                                .sessionId("native-session")
                                .build();
                var next = new MockModel("OK");
                try (var replacement =
                        ReActAgent.builder()
                                .name("journal-probe")
                                .model(next)
                                .threadJournalStore(store)
                                .build()) {
                    var journal = replacement.threadJournal(nextRuntime);
                    await(
                            () ->
                                    journal.readAfter(0, 1000).stream()
                                            .anyMatch(e -> e.type().equals("run/end")));
                    var checkpoint = ThreadCheckpoints.exportState(journal);
                    assertTrue(checkpoint.isShutdownInterrupted());
                    assertEquals(
                            List.of("native-original"), checkpoint.getShutdownInputMessageIds());
                    assertEquals(
                            List.of("ORIGINAL"),
                            checkpoint.getContext().stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList());
                    await(() -> mgr.getActiveRequestCount() == 0);
                    mgr.resetForTesting();
                    var msg =
                            same
                                    ? input("native-original", "ORIGINAL")
                                    : input("native-other", "NEW");
                    assertNotNull(
                            replacement
                                    .call(List.of(msg), nextRuntime)
                                    .block(Duration.ofSeconds(6)));
                    var seen =
                            next.getLastMessages().stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList();
                    System.out.printf(
                            "native journal recovery same=%s, model input=%s%n", same, seen);
                    assertEquals(same ? List.of("ORIGINAL") : List.of("ORIGINAL", "NEW"), seen);
                }
            } finally {
                task.dispose();
            }
        } finally {
            mgr.resetForTesting();
        }
    }

    private static void await(java.util.function.BooleanSupplier ready)
            throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(ready.getAsBoolean(), "expected checkpoint condition did not occur");
    }

    private static Msg input(String id, String text) {
        return Msg.builder()
                .id(id)
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }
}
