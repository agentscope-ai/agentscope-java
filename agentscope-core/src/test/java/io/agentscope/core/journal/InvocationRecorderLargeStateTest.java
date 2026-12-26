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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class InvocationRecorderLargeStateTest {
    private static final int IMAGE_COUNT = 23;
    private static final int IMAGE_DATA_LENGTH = 250_000;
    private static final long PENDING_BUFFER_LIMIT = 16L * 1024 * 1024;

    @Test
    void newTurnFirstPrepareModelDoesNotDuplicateStartupCheckpointIntoPendingBuffer() {
        var log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user", "agent", "session", "thread"), null);
        var baselineContext = largeContext();
        var baselineState =
                AgentState.builder()
                        .sessionId("session")
                        .threadId("thread")
                        .userId("user")
                        .context(baselineContext)
                        .build();
        ThreadCheckpoints.initialize(log, baselineState, "test-baseline", 1);
        // Production restores the baseline AgentState from the checkpoint JSON before start.
        var loadedState = AgentState.fromJsonString(baselineState.toJson());
        var newUser = newUser("new-user", "continue");
        var context = new ArrayList<>(loadedState.getContext());
        context.add(newUser);
        var state =
                AgentState.builder()
                        .sessionId("session")
                        .threadId("thread")
                        .userId("user")
                        .context(context)
                        .build();
        var model = model("test-model");
        var recorder = new InvocationRecorder(log, "turn-new", "run-new", null);
        try {
            // The input enters AgentState after the deferred invocation start, as in
            // ReActAgent, so the first state capture sees a changed state.
            recorder.start(List.of(newUser), loadedState, true, () -> false).block();
            recorder.prepareModel(
                            new ModelCallInput(state.getContext(), List.of(), options(), model),
                            "call-1",
                            "REASONING",
                            state)
                    .block();
        } finally {
            recorder.close();
        }

        var turnEvents =
                log.readAfter(0, 1000).stream()
                        .filter(event -> "turn-new".equals(event.turnId()))
                        .toList();
        var checkpoints =
                turnEvents.stream()
                        .filter(event -> "state/checkpoint".equals(event.type()))
                        .toList();
        var requests =
                turnEvents.stream()
                        .filter(event -> "request/prepared".equals(event.type()))
                        .toList();
        assertEquals(1, checkpoints.size());
        assertEquals("before_model", checkpoints.get(0).data().get("reason"));
        assertEquals(state.toJson(), checkpoints.get(0).data().get("stateJson"));
        assertEquals(1, requests.size());
        assertEquals("call-1", requests.get(0).data().get("modelCallId"));
        assertTrue(
                turnEvents.stream()
                        .anyMatch(
                                event ->
                                        "input/applied".equals(event.type())
                                                && "new-user".equals(event.data().get("inputId"))),
                "the new input receipt must still be recorded");
        assertTrue(
                turnEvents.stream()
                        .anyMatch(
                                event ->
                                        "message/user".equals(event.type())
                                                && event.data().get("message")
                                                        instanceof Map<?, ?> message
                                                && "new-user".equals(message.get("id"))),
                "the new user message event must still be recorded");
        long newMessageSeq =
                turnEvents.stream()
                        .filter(
                                event ->
                                        "message/user".equals(event.type())
                                                && event.data().get("message")
                                                        instanceof Map<?, ?> message
                                                && "new-user".equals(message.get("id")))
                        .mapToLong(JournalEvent::seq)
                        .findFirst()
                        .orElseThrow();
        assertTrue(
                checkpoints.get(0).seq() > newMessageSeq,
                "the relocated checkpoint must follow the facts its state already contains");
        assertTrue(
                checkpoints.get(0).seq() < requests.get(0).seq(),
                "the relocated checkpoint must precede the prepared model request");

        long stateChars = state.toJson().length();
        assertTrue(
                checkpoints.get(0).payloadJson().getBytes(StandardCharsets.UTF_8).length
                        < stateChars + 200_000,
                "the startup checkpoint must stay bounded to one captured state");
        assertTrue(
                requests.get(0).payloadJson().getBytes(StandardCharsets.UTF_8).length
                        < stateChars + 200_000,
                "the prepared request must stay bounded to one captured message list");
        long totalBytes =
                turnEvents.stream()
                        .mapToLong(
                                event ->
                                        event.payloadJson().getBytes(StandardCharsets.UTF_8).length)
                        .sum();
        assertTrue(
                totalBytes < PENDING_BUFFER_LIMIT,
                "the first prepareModel batch must fit inside the pending buffer");

        var projection = JournalProjection.read(log);
        assertStateEquals(state, projection.restore());
        assertEquals(new AgentExecutionPosition(0, 0), projection.executionPosition());
    }

    @Test
    void dedupedStartupCheckpointStillPersistsExecutionPositionChanges() {
        var log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user", "agent", "session", "position"), null);
        var baselineState =
                AgentState.builder()
                        .sessionId("session")
                        .threadId("position")
                        .userId("user")
                        .build();
        ThreadCheckpoints.initialize(log, baselineState, "test-baseline", 1);
        var newUser = newUser("new-user", "continue");
        var context = new ArrayList<>(baselineState.getContext());
        context.add(newUser);
        var state =
                AgentState.builder()
                        .sessionId("session")
                        .threadId("position")
                        .userId("user")
                        .context(context)
                        .build();
        var recorder = new InvocationRecorder(log, "turn", "run", null);
        try {
            recorder.start(List.of(newUser), state, true, () -> false).block();
            recorder.step(0);
            recorder.reasoningCompleted(0);
            recorder.prepareModel(
                            new ModelCallInput(
                                    state.getContext(), List.of(), options(), model("test-model")),
                            "call",
                            "REASONING",
                            state)
                    .block();
        } finally {
            recorder.close();
        }

        var checkpoints =
                log.readAfter(0, 100).stream()
                        .filter(
                                event ->
                                        "turn".equals(event.turnId())
                                                && "state/checkpoint".equals(event.type()))
                        .toList();
        assertEquals(1, checkpoints.size());
        assertEquals("before_model", checkpoints.get(0).data().get("reason"));
        assertEquals(
                Map.of("reasoningIteration", 1, "actingIteration", 0),
                checkpoints.get(0).data().get("executionPosition"));

        var projection = JournalProjection.read(log);
        assertEquals(new AgentExecutionPosition(1, 0), projection.executionPosition());
        assertStateEquals(state, projection.restore());
    }

    @Test
    void startupCheckpointDeduplicationStillEmitsFieldChangesMadeBeforeStart() {
        var log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user", "agent", "session", "facts"), null);
        var baseline =
                AgentState.builder().sessionId("session").threadId("facts").userId("user").build();
        ThreadCheckpoints.initialize(log, baseline, "test-baseline", 1);
        var state = AgentState.fromJsonString(baseline.toJson());
        state.getPlanModeContext().setPlanActive(true);
        var recorder = new InvocationRecorder(log, "turn", "run", null);
        try {
            recorder.start(List.of(), state, true, () -> false).block();
            recorder.prepareModel(
                            new ModelCallInput(
                                    state.getContext(), List.of(), options(), model("test-model")),
                            "call",
                            "REASONING",
                            state)
                    .block();
        } finally {
            recorder.close();
        }

        var turnEvents =
                log.readAfter(0, 100).stream()
                        .filter(event -> "turn".equals(event.turnId()))
                        .toList();
        assertTrue(
                turnEvents.stream().anyMatch(event -> "plan/changed".equals(event.type())),
                "changes made before start must still be emitted as state facts");
        var checkpoints =
                turnEvents.stream()
                        .filter(event -> "state/checkpoint".equals(event.type()))
                        .toList();
        assertEquals(1, checkpoints.size());
        assertEquals("run_start", checkpoints.get(0).data().get("reason"));
        assertTrue(JournalProjection.read(log).restore().getPlanModeContext().isPlanActive());
    }

    @Test
    void deferredStartupCommitClearsBufferingAndSchedulesLaterAppends() throws Exception {
        var log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user", "agent", "session", "later"), null);
        var state =
                AgentState.builder().sessionId("session").threadId("later").userId("user").build();
        ThreadCheckpoints.initialize(log, state, "test-baseline", 1);
        var recorder = new InvocationRecorder(log, "turn", "run", null);
        try {
            recorder.start(List.of(), state, true, () -> false).block();
            recorder.prepareModel(
                            new ModelCallInput(
                                    state.getContext(), List.of(), options(), model("test-model")),
                            "call",
                            "REASONING",
                            state)
                    .block();
            long before = log.head().seq();
            recorder.append("step/start", Map.of("stepId", "later", "iteration", 0));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (log.head().seq() == before && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(
                    log.head().seq() > before,
                    "the startup commit must clear buffering so later appends flush automatically");
        } finally {
            recorder.close();
        }
    }

    @Test
    void stateCapturedWhileCommitIsInflightIsPersistedInTheSuffix() throws Exception {
        var log =
                spy(
                        new InMemoryThreadJournalStore()
                                .open(new ThreadKey("user", "agent", "session", "inflight"), null));
        var baseline =
                AgentState.builder()
                        .sessionId("session")
                        .threadId("inflight")
                        .userId("user")
                        .build();
        ThreadCheckpoints.initialize(log, baseline, "test-baseline", 1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            entered.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            return call.callRealMethod();
                        })
                .when(log)
                .commit(any(), anyString(), anyLong(), anyList());
        var recorder = new InvocationRecorder(log, "turn", "run", null);
        try {
            recorder.start(List.of(), baseline, true, () -> false).block();
            var inflight = CompletableFuture.runAsync(recorder::flushNow);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var changed = AgentState.fromJsonString(baseline.toJson());
            changed.getPlanModeContext().setPlanActive(true);
            recorder.captureState(changed, "before_model");
            release.countDown();
            inflight.get(5, TimeUnit.SECONDS);
            AgentState restored = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                restored = JournalProjection.read(log).restore();
                if (restored != null && restored.getPlanModeContext().isPlanActive()) break;
                Thread.sleep(20);
            }
            assertTrue(
                    restored != null && restored.getPlanModeContext().isPlanActive(),
                    "the suffix checkpoint must be flushed automatically after the startup commit");
        } finally {
            release.countDown();
            recorder.close();
        }
    }

    private static void assertStateEquals(AgentState expected, AgentState actual) {
        var codec = JsonUtils.getJsonCodec();
        assertEquals(
                codec.fromJson(expected.toJson(), Map.class),
                codec.fromJson(actual.toJson(), Map.class));
    }

    private static List<Msg> largeContext() {
        String imageData = "QUJD".repeat(IMAGE_DATA_LENGTH / 4);
        var context = new ArrayList<Msg>();
        for (int i = 0; i < IMAGE_COUNT; i++) {
            var image =
                    ImageBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/png")
                                            .data(imageData)
                                            .build())
                            .build();
            var result =
                    ToolResultBlock.builder()
                            .id("call-" + i)
                            .name("read_file")
                            .output(List.of(TextBlock.builder().text("ok").build(), image))
                            .build();
            context.add(
                    ToolResultMessage.builder()
                            .id("image-" + i)
                            .name("read_file")
                            .content(List.of(result))
                            .build());
        }
        for (int i = 0; i < 200; i++) {
            context.add(
                    Msg.builder()
                            .id("text-" + i)
                            .name(i % 2 == 0 ? "user" : "assistant")
                            .role(i % 2 == 0 ? MsgRole.USER : MsgRole.ASSISTANT)
                            .textContent("message " + i)
                            .build());
        }
        return List.copyOf(context);
    }

    private static UserMessage newUser(String id, String text) {
        return UserMessage.builder().id(id).name("user").textContent(text).build();
    }

    private static GenerateOptions options() {
        return GenerateOptions.builder().build();
    }

    private static Model model(String name) {
        return new Model() {
            @Override
            public String getModelName() {
                return name;
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }
        };
    }
}
