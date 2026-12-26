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
package io.agentscope.spring.boot.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.spring.boot.admin.dto.CompactRequest;
import io.agentscope.spring.boot.admin.dto.CompactResponse;
import io.agentscope.spring.boot.admin.properties.AdminProperties;
import io.agentscope.spring.boot.admin.registry.InMemoryAgentRegistry;
import io.agentscope.spring.boot.admin.snapshot.SnapshotStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class SessionOperationsCompactionTest {

    private static final List<String> ORIGINAL = List.of("first unique fact", "second message");

    @ParameterizedTest
    @MethodSource("failureInputs")
    void failedDefaultModelKeepsHistorySummaryPersistenceAndUndoRedo(
            String prior, boolean replace) {
        FakeModel model =
                new FakeModel(() -> Flux.error(new IllegalStateException("summary unavailable")));
        try (Fixture f = new Fixture(prior, model, new ModelSummarizationStrategy())) {
            f.seedUndoAndRedo();
            f.assertUnchanged(f.compact(1, replace), prior, 1, 1);
            assertEquals(1, model.calls.get());
        }
    }

    static Stream<Arguments> failureInputs() {
        return Stream.of(
                Arguments.of("old", false),
                Arguments.of("old", true),
                Arguments.of("", false),
                Arguments.of("", true));
    }

    @ParameterizedTest
    @MethodSource("unsuccessfulStrategies")
    void unsuccessfulCustomStrategyDoesNotFoldOrConsumeRedo(
            String name, SummarizationStrategy strategy) {
        try (Fixture f = new Fixture("old", new FakeModel(() -> answer("unused")), strategy)) {
            f.seedUndoAndRedo();
            f.assertUnchanged(f.compact(1, false), "old", 1, 1);
            assertEquals(0, f.model.calls.get(), name);
        }
    }

    static Stream<Arguments> unsuccessfulStrategies() {
        return Stream.of(
                Arguments.of("empty", (SummarizationStrategy) (model, old, folds) -> Mono.empty()),
                Arguments.of(
                        "blank", (SummarizationStrategy) (model, old, folds) -> Mono.just(" \n ")),
                Arguments.of(
                        "asynchronous error",
                        (SummarizationStrategy)
                                (model, old, folds) ->
                                        Mono.error(
                                                new IllegalStateException("summary unavailable"))),
                Arguments.of(
                        "synchronous error",
                        (SummarizationStrategy)
                                (model, old, folds) -> {
                                    throw new IllegalStateException("summary unavailable");
                                }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \n "})
    void defaultModelWithoutSummaryTextDoesNotFold(String text) {
        FakeModel model = new FakeModel(() -> text.isEmpty() ? Flux.empty() : answer(text));
        try (Fixture f = new Fixture("old", model, new ModelSummarizationStrategy())) {
            f.seedUndoAndRedo();
            f.assertUnchanged(f.compact(1, false), "old", 1, 1);
            assertEquals(1, model.calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulCompactionIsPersistedAndCanBeUndoneAndRedone(boolean replace) {
        FakeModel model = new FakeModel(() -> answer("new summary"));
        try (Fixture f = new Fixture("old", model, new ModelSummarizationStrategy())) {
            String expected = replace ? "new summary" : "old\n\nnew summary";
            CompactResponse response = f.compact(1, replace);
            assertEquals(2, response.messagesBefore());
            assertEquals(1, response.messagesAfter());
            assertEquals(3, response.summaryLengthBefore());
            assertEquals(expected.length(), response.summaryLengthAfter());
            f.assertLiveAndPersisted(expected, List.of("second message"), 1);
            assertEquals(1, f.snapshots.undoDepth(f.sessionId()));
            assertEquals(0, f.snapshots.redoDepth(f.sessionId()));

            var undo = f.ops.undo(f.agent.getAgentId()).block(Duration.ofSeconds(5));
            assertTrue(undo.restored());
            assertEquals(0, undo.undoDepth());
            assertEquals(1, undo.redoDepth());
            f.assertLiveAndPersisted("old", ORIGINAL, 2);

            var redo = f.ops.redo(f.agent.getAgentId()).block(Duration.ofSeconds(5));
            assertTrue(redo.restored());
            assertEquals(1, redo.undoDepth());
            assertEquals(0, redo.redoDepth());
            f.assertLiveAndPersisted(expected, List.of("second message"), 3);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSuccessfulSummaryEqualToThePreviousSummaryStillCompacts(boolean replace) {
        try (Fixture f =
                new Fixture(
                        "same",
                        new FakeModel(() -> answer("unused")),
                        (model, old, folds) -> Mono.just(old))) {
            f.seedUndoAndRedo();
            CompactResponse response = f.compact(1, replace);
            assertEquals(1, response.messagesAfter());
            String expected = replace ? "same" : "same\n\nsame";
            f.assertLiveAndPersisted(expected, List.of("second message"), 1);
            assertEquals(2, f.snapshots.undoDepth(f.sessionId()));
            assertEquals(0, f.snapshots.redoDepth(f.sessionId()));
        }
    }

    @Test
    void noMessagesNeedFoldingDoesNotCallTheModelOrConsumeRedo() {
        FakeModel model = new FakeModel(() -> answer("unused"));
        try (Fixture f = new Fixture("old", model, new ModelSummarizationStrategy())) {
            f.seedUndoAndRedo();
            f.assertUnchanged(f.compact(2, false), "old", 1, 1);
            assertEquals(0, model.calls.get());
        }
    }

    @Test
    void aPersistenceFailureIsNotReportedAsSuccessfulNoOp() {
        FakeModel model = new FakeModel(() -> answer("new summary"));
        try (Fixture f = new Fixture("old", model, new ModelSummarizationStrategy())) {
            f.store.rejectWrites = true;
            IllegalStateException failure =
                    assertThrows(IllegalStateException.class, () -> f.compact(1, false));
            assertEquals("persistence unavailable", failure.getMessage());
            assertEquals(1, model.calls.get());
        }
    }

    private static Flux<ChatResponse> answer(String text) {
        return Flux.just(
                ChatResponse.builder()
                        .content(List.<ContentBlock>of(TextBlock.builder().text(text).build()))
                        .build());
    }

    private static final class FakeModel implements Model {
        private final Supplier<Flux<ChatResponse>> output;
        private final AtomicInteger calls = new AtomicInteger();

        FakeModel(Supplier<Flux<ChatResponse>> output) {
            this.output = output;
        }

        @Override
        public String getModelName() {
            return "offline-fixture";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            calls.incrementAndGet();
            return output.get();
        }
    }

    private static final class RecordingStore extends InMemoryAgentStateStore {
        private final AtomicInteger writes = new AtomicInteger();
        private volatile String lastSummary;
        private volatile List<String> lastMessages;
        private volatile boolean rejectWrites;

        @Override
        public void save(String userId, String sessionId, String key, State value) {
            if (rejectWrites) {
                throw new IllegalStateException("persistence unavailable");
            }
            super.save(userId, sessionId, key, value);
            if (value instanceof AgentState state) {
                lastSummary = state.getSummary();
                lastMessages = texts(state);
                writes.incrementAndGet();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final RecordingStore store = new RecordingStore();
        private final FakeModel model;
        private final ReActAgent agent;
        private final AgentState state;
        private final SnapshotStore snapshots = new SnapshotStore();
        private final SessionOperations ops;
        private final int initialWrites;

        Fixture(String prior, FakeModel model, SummarizationStrategy strategy) {
            this.model = model;
            agent =
                    ReActAgent.builder()
                            .name("compact-probe")
                            .sysPrompt("fixture")
                            .model(model)
                            .stateStore(store)
                            .build();
            state = agent.getAgentState();
            state.setSummary(prior);
            state.contextMutable()
                    .add(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .name("user")
                                    .textContent(ORIGINAL.get(0))
                                    .build());
            state.contextMutable()
                    .add(
                            Msg.builder()
                                    .role(MsgRole.ASSISTANT)
                                    .name(agent.getName())
                                    .textContent(ORIGINAL.get(1))
                                    .build());

            RuntimeContext context =
                    RuntimeContext.builder()
                            .sessionId(state.getSessionId())
                            .threadId(state.getThreadId())
                            .build();
            store.save(
                    state.getUserId(),
                    state.getSessionId(),
                    agent.threadKey(context).stateEntry("agent_state"),
                    state);
            initialWrites = store.writes.get();

            InMemoryAgentRegistry registry = new InMemoryAgentRegistry();
            registry.register(agent);
            ops = new SessionOperations(registry, strategy, new AdminProperties(), snapshots);
        }

        String sessionId() {
            return state.getSessionId();
        }

        CompactResponse compact(int keepLast, boolean replace) {
            return ops.compact(agent.getAgentId(), new CompactRequest(keepLast, replace))
                    .block(Duration.ofSeconds(5));
        }

        void seedUndoAndRedo() {
            String json = state.toJson();
            snapshots.push(sessionId(), json);
            snapshots.push(sessionId(), json);
            assertTrue(snapshots.undo(sessionId(), json).isPresent());
            assertEquals(1, snapshots.undoDepth(sessionId()));
            assertEquals(1, snapshots.redoDepth(sessionId()));
        }

        void assertUnchanged(CompactResponse result, String prior, int undo, int redo) {
            assertEquals(2, result.messagesBefore());
            assertEquals(2, result.messagesAfter());
            assertEquals(prior.length(), result.summaryLengthBefore());
            assertEquals(prior.length(), result.summaryLengthAfter());
            assertLiveAndPersisted(prior, ORIGINAL, 0);
            assertEquals(undo, snapshots.undoDepth(sessionId()));
            assertEquals(redo, snapshots.redoDepth(sessionId()));
        }

        void assertLiveAndPersisted(
                String expectedSummary, List<String> expectedMessages, int writes) {
            assertEquals(expectedSummary, state.getSummary());
            assertEquals(expectedMessages, texts(state));
            assertEquals(expectedSummary, store.lastSummary);
            assertEquals(expectedMessages, store.lastMessages);
            assertEquals(initialWrites + writes, store.writes.get());
        }

        @Override
        public void close() {
            agent.close();
        }
    }

    private static List<String> texts(AgentState state) {
        return state.getContext().stream().map(Msg::getTextContent).toList();
    }
}
