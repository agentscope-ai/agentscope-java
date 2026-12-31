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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.state.TaskRequirement;
import io.agentscope.core.state.TaskVerification;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

@Isolated
class RecoveryIndexTest {
    private static final String INDEX = "test/recovery-v1.json";
    private final Storage storage = new Storage();
    private final UserMessage original = new UserMessage("before compaction");

    private static final class Storage implements AtomicJournalStorage {
        final Map<String, Value> values = new HashMap<>();
        int lists, blobs, segments, writes;
        boolean reject, fail;

        public Value read(String path) {
            if (path.contains("/blobs/")) blobs++;
            if (path.contains("/commits/")) segments++;
            return values.get(path);
        }

        public boolean compareAndSet(String path, long version, byte[] bytes) {
            if (INDEX.equals(path)) {
                if (fail) throw new JournalException("unavailable");
                if (reject) return false;
            }
            if ((values.containsKey(path) ? values.get(path).version() : 0) != version)
                return false;
            writes++;
            values.put(path, new Value(version + 1, bytes));
            return true;
        }

        public List<String> listPaths(String prefix) {
            lists++;
            return values.keySet().stream().filter(key -> key.startsWith(prefix)).toList();
        }

        void reset() {
            lists = blobs = segments = writes = 0;
        }
    }

    private AtomicThreadJournal open() {
        return new AtomicThreadJournal(storage, "test");
    }

    private JournalEvent event(long seq, String type, Map<String, Object> data) {
        String run = seq <= 66 ? "early" : "late";
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "event-" + seq,
                seq,
                1,
                type,
                run,
                run + "-turn",
                true,
                JsonUtils.getJsonCodec().toJson(data));
    }

    private void append(List<JournalEvent> events) {
        append("batch-" + original.getId() + "-" + open().head().seq(), events);
    }

    private void append(String batch, List<JournalEvent> events) {
        var log = open();
        var writer = log.acquire("seed", Duration.ofMinutes(1));
        try {
            log.commit(writer, batch, log.head().seq(), events);
        } finally {
            log.release(writer);
        }
    }

    private void seed(JournalEvent extra) {
        var events = new ArrayList<JournalEvent>();
        events.add(event(1, "run/start", Map.of()));
        events.add(event(2, "message/user", Map.of("message", original)));
        events.add(event(3, "request/prepared", Map.of("body", "x".repeat(70000))));
        events.add(extra);
        for (int i = 5; i <= 64; i++) events.add(event(i, "model/chunk", Map.of()));
        append(events);
        append(
                List.of(
                        event(
                                65,
                                "state/checkpoint",
                                Map.of(
                                        "stateJson",
                                        AgentState.builder().build().toJson(),
                                        "executionPosition",
                                        new AgentExecutionPosition(3, 2))),
                        event(66, "run/end", Map.of("status", "completed"))));
    }

    private JournalProjection full() {
        return JournalProjection.read(open(), e -> {});
    }

    private void warm() {
        seed(event(4, "context/replaced", Map.of()));
        new InvocationRecorder(open(), null).close();
        assertNotNull(storage.values.get(INDEX));
        storage.reset();
    }

    @Test
    void reopenedWriterAndInspectionSkipOldPayloadsButKeepIdentities() {
        warm();
        var expected = full();
        storage.reset();
        assertEquals(expected, JournalProjection.read(open()));
        assertEquals(1, storage.segments);
        assertEquals(0, storage.writes);
        var recorder = new InvocationRecorder(open(), "new");
        try {
            assertEquals(expected, recorder.initial());
            assertEquals(Set.of(original.getId()), recorder.acceptedMessageIds());
        } finally {
            recorder.close();
        }
        assertEquals(0, storage.blobs);
        assertEquals(0, storage.lists);
        var observed = new ArrayList<JournalEvent>();
        assertEquals(expected, JournalProjection.read(open(), observed::add));
        assertEquals(66, observed.size());
        assertEquals(1, storage.blobs);
        assertThrows(
                JournalException.class, () -> new InvocationRecorder(open(), null, "early", null));
        storage.reset();
        new InvocationRecorder(open(), "early-turn").close();
        assertEquals(1, storage.blobs);
    }

    @Test
    void crashAndUnknownDispatchRemainVisible() {
        warm();
        append(
                List.of(
                        event(67, "run/start", Map.of()),
                        event(68, "tool/dispatch", Map.of("toolCallId", "call"))));
        var actual = JournalProjection.read(open());
        assertEquals(0, storage.lists);
        assertEquals(full(), actual);
        assertEquals(Set.of("late"), actual.activeRuns());
        assertEquals(Set.of("call"), actual.uncertainToolCalls());
        assertThrows(JournalException.class, () -> new InvocationRecorder(open(), null));
        assertThrows(
                JournalException.class,
                () -> ThreadStateAccess.update(open(), () -> null, "admin", s -> {}));
    }

    @Test
    void priorResultsStillResolvePendingToolCalls() {
        var result =
                Map.of("type", "tool_result", "id", "call", "name", "tool", "output", List.of());
        seed(event(4, "action/end", Map.of("toolCallId", "call", "result", result)));
        new InvocationRecorder(open(), null).close();
        assertNotNull(storage.values.get(INDEX));
        var state = AgentState.builder().build();
        var request = ToolUseBlock.builder().id("call").name("tool").input(Map.of()).build();
        state.contextMutable().add(AssistantMessage.builder().content(request).build());
        append(List.of(event(67, "state/checkpoint", Map.of("stateJson", state.toJson()))));
        storage.reset();
        var actual = JournalProjection.read(open());
        assertTrue(storage.lists > 0);
        var restored = actual.restore().getContext();
        assertEquals(2, restored.size());
        // Synthetic recovered tool result carries the replay timestamp.
        var expected = full().restore().getContext();
        assertEquals(expected.get(0), restored.get(0));
        assertEquals("recovered_call", restored.get(1).getId());
        assertEquals(expected.get(1).getContent(), restored.get(1).getContent());
        assertTrue(actual.uncertainToolCalls().isEmpty());
    }

    @Test
    void administrativeCheckpointAndVerificationMatchFullReplay() {
        warm();
        var replacement = new UserMessage("after compaction");
        var task = new TaskContextState();
        task.beginTask(new TaskContextState.Scope("task", "objective", "caller"), 0);
        var requirement = task.propose(TaskRequirement.Kind.ACCEPTANCE_CRITERION, "test", "caller");
        task.decide(
                requirement.id(),
                TaskRequirement.Status.CONFIRMED,
                new TaskRequirement.Decision(TaskRequirement.Authority.CALLER, "config"),
                task.getRevision());
        task.setSubjectVersion("v1", task.getRevision());
        var snapshot =
                ThreadStateAccess.update(
                        open(),
                        () -> null,
                        "admin",
                        state -> state.contextMutable().add(replacement));
        append(
                List.of(
                        event(
                                snapshot.asOfSeq() + 1,
                                "state/checkpoint",
                                Map.of(
                                        "stateJson",
                                        AgentState.builder()
                                                .tasksContext(task)
                                                .context(List.of(replacement))
                                                .build()
                                                .toJson()))));
        var report =
                new TaskVerification(
                        "id",
                        requirement.id(),
                        "act",
                        "check",
                        TaskVerification.Outcome.PASSED,
                        "ok",
                        task.getEvidenceBinding(),
                        1);
        append(
                List.of(
                        event(
                                snapshot.asOfSeq() + 2,
                                "verification/result",
                                Map.of("verification", report))));
        var expected = full();
        storage.reset();
        var recorder = new InvocationRecorder(open(), null);
        try {
            assertEquals(expected, recorder.initial());
            assertTrue(recorder.acceptedMessageIds().contains(original.getId()));
            assertEquals(
                    replacement.getId(), recorder.initial().restore().getContext().get(0).getId());
            assertEquals(0, storage.lists);
        } finally {
            recorder.close();
        }
    }

    @Test
    void missingCorruptOrUnwritableHintsAreDisposable() {
        seed(event(4, "context/replaced", Map.of()));
        var expected = full();
        storage.fail = true;
        new InvocationRecorder(open(), null).close();
        assertFalse(storage.values.containsKey(INDEX));
        storage.fail = false;
        storage.reject = true;
        new InvocationRecorder(open(), null).close();
        assertFalse(storage.values.containsKey(INDEX));
        storage.reject = false;
        storage.values.put(INDEX, new AtomicJournalStorage.Value(5, new byte[] {1}));
        assertEquals(expected, JournalProjection.read(open()));
        assertEquals(5, storage.values.get(INDEX).version());
        new InvocationRecorder(open(), null).close();
        assertEquals(6, storage.values.get(INDEX).version());
        storage.reset();
        assertEquals(expected, JournalProjection.read(open()));
        assertEquals(0, storage.lists);
    }

    @Test
    void divergentAndOverlongSuffixesRequireFullReplay() {
        warm();
        var other = new RecoveryIndexTest();
        other.warm();
        storage.values.put(INDEX, other.storage.values.get(INDEX));
        new InvocationRecorder(open(), null).close();
        assertTrue(storage.lists > 0);
        var events = new ArrayList<JournalEvent>();
        for (int i = 67; i <= 323; i++) events.add(event(i, "model/chunk", Map.of()));
        append(events);
        storage.reset();
        assertEquals(323, JournalProjection.read(open()).asOfSeq());
        assertEquals(0, storage.lists);
        for (int i = 324; i <= 388; i++) {
            append(List.of(event(i, "model/chunk", Map.of())));
        }
        storage.reset();
        assertEquals(388, JournalProjection.read(open()).asOfSeq());
        assertEquals(1, storage.lists);
    }

    @Test
    void requiredExtensionsAndDamagedCommittedBlobsStillFail() {
        warm();
        append(List.of(event(67, "custom/unknown", Map.of())));
        assertThrows(JournalException.class, () -> JournalProjection.read(open()));
        var other = new RecoveryIndexTest();
        other.warm();
        other.append(List.of(event(67, "model/chunk", Map.of("body", "b".repeat(70000)))));
        other.storage.values.keySet().removeIf(key -> key.contains("/blobs/"));
        assertThrows(JournalException.class, () -> JournalProjection.read(other.open()));
    }

    @Test
    void nonEmptyCodecRefreshesIndexAcrossTwelveCallsWithoutTurnIds() {
        var previous = JsonUtils.getJsonCodec();
        var codec = new JacksonJsonCodec();
        codec.getObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_EMPTY);
        JsonUtils.setJsonCodec(codec);
        try {
            Model model =
                    new Model() {
                        public String getModelName() {
                            return "stub";
                        }

                        public Flux<ChatResponse> stream(
                                List<Msg> messages,
                                List<ToolSchema> tools,
                                GenerateOptions options) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("reply")
                                                                    .build()))
                                            .build());
                        }
                    };
            var context = RuntimeContext.builder().userId("user").sessionId("session").build();
            try (var agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(model)
                            .threadJournalStore((key, rc) -> open())
                            .build()) {
                long previousVersion = 0;
                for (int i = 1; i <= 12; i++) {
                    agent.call(List.of(new UserMessage("question " + i)), context)
                            .block(Duration.ofSeconds(30));
                    long seq = open().head().seq();
                    var index = storage.values.get(INDEX);
                    if (seq < 64) {
                        assertNull(index);
                    } else {
                        assertNotNull(index);
                        assertTrue(index.version() > previousVersion);
                        previousVersion = index.version();
                    }
                }
                assertTrue(previousVersion >= 2);
                var expected = full();
                storage.reset();
                assertEquals(expected, JournalProjection.read(open()));
                // ReActAgent commits saveStateToSession (state/checkpoint) before finish() commits
                // run/output, step/end, and run/end, so suffix replay reads 2 segments.
                assertEquals(2, storage.segments);
                assertEquals(0, storage.lists);
                assertEquals(24, agent.getAgentState(context).getContext().size());
            }
        } finally {
            JsonUtils.setJsonCodec(previous);
        }
    }

    @Test
    void nonEmptyCodecPreservesEmptyMessageSet() {
        var previous = JsonUtils.getJsonCodec();
        var codec = new JacksonJsonCodec();
        codec.getObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_EMPTY);
        JsonUtils.setJsonCodec(codec);
        try {
            var events = prefix(null, false);
            events.addAll(boundary());
            append(events);
            new InvocationRecorder(open(), null).close();
            var expected = full();
            storage.reset();
            var recorder = new InvocationRecorder(open(), null);
            try {
                assertEquals(Set.of(), recorder.acceptedMessageIds());
                assertEquals(expected, recorder.initial());
                assertEquals(0, storage.lists);
            } finally {
                recorder.close();
            }
        } finally {
            JsonUtils.setJsonCodec(previous);
        }
    }

    private List<JournalEvent> prefix(UserMessage message, boolean pending) {
        var events = new ArrayList<JournalEvent>();
        events.add(event(1, "run/start", Map.of()));
        if (message != null) events.add(event(2, "message/user", Map.of("message", message)));
        while (events.size() < 63) events.add(event(events.size() + 1, "model/chunk", Map.of()));
        events.add(
                pending
                        ? event(64, "tool/dispatch", Map.of("toolCallId", "pending"))
                        : event(64, "model/chunk", Map.of()));
        return events;
    }

    private List<JournalEvent> boundary() {
        return List.of(
                event(
                        65,
                        "state/checkpoint",
                        Map.of("stateJson", AgentState.builder().build().toJson())),
                event(66, "run/end", Map.of("status", "completed")));
    }

    private void copyIndex(RecoveryIndexTest source) {
        assertEquals(source.open().head(), open().head());
        new InvocationRecorder(source.open(), null).close();
        assertNotNull(source.storage.values.get(INDEX));
        storage.values.put(INDEX, source.storage.values.get(INDEX));
        storage.reset();
    }

    @Test
    void sameFinalBatchAndEventsCannotHideDispatchInDifferentParent() {
        var other = new RecoveryIndexTest();
        var last = boundary();
        other.append("firstA", prefix(other.original, false));
        other.append("last", last);
        append("firstB", prefix(original, true));
        append("last", last);
        copyIndex(other);
        assertPending();
    }

    @Test
    void sameParentAndTerminalIdsCannotHideDifferentBoundaryContents() {
        var other = new RecoveryIndexTest();
        var events = prefix(original, false);
        var first = events.subList(0, 63);
        other.append("first", first);
        append("first", first);
        var last = boundary();
        other.append("last", List.of(events.get(63), last.get(0), last.get(1)));
        append(
                "last",
                List.of(
                        event(64, "tool/dispatch", Map.of("toolCallId", "pending")),
                        last.get(0),
                        last.get(1)));
        copyIndex(other);
        assertPending();
    }

    private void assertPending() {
        var expected = full();
        assertEquals(Set.of("pending"), expected.uncertainToolCalls());
        assertEquals(
                expected.uncertainToolCalls(), JournalProjection.read(open()).uncertainToolCalls());
        var error =
                assertThrows(JournalException.class, () -> new InvocationRecorder(open(), null));
        assertTrue(error.getMessage().contains("Explicit reconciliation required"));
        assertTrue(error.getMessage().contains("pending"));
        storage.values.remove(INDEX);
        assertEquals(
                error.getMessage(),
                assertThrows(JournalException.class, () -> new InvocationRecorder(open(), null))
                        .getMessage());
    }

    @Test
    void sameFinalBatchDoesNotImportForeignMessagesOrLoseRunGuards() {
        var other = new RecoveryIndexTest();
        var last = boundary();
        other.append("firstA", prefix(other.original, false));
        other.append("last", last);
        var events = prefix(original, false);
        events.set(
                2,
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "e3",
                        3,
                        1,
                        "model/chunk",
                        "onlyB",
                        null,
                        true,
                        "{}"));
        append("firstB", events);
        append("last", last);
        copyIndex(other);
        var recorder = new InvocationRecorder(open(), null);
        try {
            assertEquals(Set.of(original.getId()), recorder.acceptedMessageIds());
            assertEquals(full(), recorder.initial());
        } finally {
            recorder.close();
        }
        storage.values.put(INDEX, other.storage.values.get(INDEX));
        var error =
                assertThrows(
                        JournalException.class,
                        () -> new InvocationRecorder(open(), null, "onlyB", null));
        assertTrue(error.getMessage().contains("Run ID already used"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "runs",
                "turns",
                "messages",
                "actions",
                "boundaryHash",
                "nullElement",
                "blankId"
            })
    void incompleteChecksummedIndexNeverSeedsRecordedMessages(String invalid) throws Exception {
        warm();
        var mapper = new JacksonJsonCodec().getObjectMapper();
        var envelope = (ObjectNode) mapper.readTree(storage.values.get(INDEX).bytes());
        var point = (ObjectNode) mapper.readTree(envelope.get("json").asText());
        point.putArray("messages").add("foreign");
        switch (invalid) {
            case "nullElement" -> point.putArray("turns").addNull();
            case "blankId" -> point.putArray("runs").add(" ");
            default -> point.remove(invalid);
        }
        String json = mapper.writeValueAsString(point);
        envelope.put("json", json);
        envelope.put("checksum", AtomicThreadJournal.hash(json.getBytes(StandardCharsets.UTF_8)));
        storage.values.put(
                INDEX, new AtomicJournalStorage.Value(2, mapper.writeValueAsBytes(envelope)));
        var recorder = new InvocationRecorder(open(), null);
        try {
            assertEquals(Set.of(original.getId()), recorder.acceptedMessageIds());
            assertEquals(1, storage.lists);
        } finally {
            recorder.close();
        }
    }

    @Test
    void streamingRepliesRefreshIndexAtFinishWithoutFullReplay() {
        var callIndex = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "streaming-stub";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int call = callIndex.incrementAndGet();
                        return Flux.range(0, 150)
                                .map(
                                        chunk ->
                                                ChatResponse.builder()
                                                        .id("reply-" + call)
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text(
                                                                                        "chunk-"
                                                                                                + chunk
                                                                                                + " ")
                                                                                .build()))
                                                        .build());
                    }
                };
        var context = RuntimeContext.builder().userId("user").sessionId("stream-session").build();
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(model)
                        .threadJournalStore((key, rc) -> open())
                        .build()) {
            long previousVersion = 0;
            for (int i = 1; i <= 6; i++) {
                if (i > 1) {
                    storage.reset();
                    var state = agent.getAgentState(context);
                    assertEquals(2 * (i - 1), state.getContext().size());
                    // Commit N-1 holds state/checkpoint and Commit N holds run/end.
                    assertEquals(2, storage.segments);
                    assertEquals(0, storage.lists);
                }
                storage.reset();
                agent.call(List.of(new UserMessage("prompt " + i)), context)
                        .block(Duration.ofSeconds(30));
                if (i > 1) {
                    assertEquals(0, storage.lists);
                }
                var index = storage.values.get(INDEX);
                assertNotNull(index);
                if (i == 1) {
                    assertEquals(1, index.version());
                } else {
                    assertTrue(index.version() > previousVersion);
                }
                previousVersion = index.version();
            }
            var expected = full();
            storage.reset();
            var actual = JournalProjection.read(open());
            assertEquals(expected, actual);
            assertEquals(2, storage.segments);
            assertEquals(0, storage.lists);
            assertEquals(12, actual.restore().getContext().size());
        }
    }

    @Test
    void midStreamCrashExceeding256EventsRecoversViaIndexAndHealsOnNextCall() {
        var context = RuntimeContext.builder().userId("user").sessionId("session").build();
        Model warmModel =
                new Model() {
                    public String getModelName() {
                        return "streaming-stub";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.range(0, 50)
                                .map(
                                        chunk ->
                                                ChatResponse.builder()
                                                        .id("warm-reply")
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text("w" + chunk)
                                                                                .build()))
                                                        .build());
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(warmModel)
                        .threadJournalStore((key, rc) -> open())
                        .build()) {
            agent.call(List.of(new UserMessage("warm")), context).block(Duration.ofSeconds(30));
        }
        assertNotNull(storage.values.get(INDEX));

        long seq = open().head().seq();
        var batch1 = new ArrayList<JournalEvent>();
        batch1.add(crashEvent(++seq, "run/start"));
        for (int i = 0; i < 99; i++) batch1.add(crashEvent(++seq, "model/chunk"));
        append(batch1);
        var batch2 = new ArrayList<JournalEvent>();
        for (int i = 0; i < 100; i++) batch2.add(crashEvent(++seq, "model/chunk"));
        append(batch2);
        var batch3 = new ArrayList<JournalEvent>();
        for (int i = 0; i < 101; i++) batch3.add(crashEvent(++seq, "model/chunk"));
        append(batch3);

        storage.reset();
        var crashed = JournalProjection.read(open());
        assertEquals(0, storage.lists);
        assertEquals(full(), crashed);
        assertEquals(Set.of("crashed-run"), crashed.activeRuns());

        long versionBefore = storage.values.get(INDEX).version();
        Model recoveryModel =
                new Model() {
                    public String getModelName() {
                        return "recovery-stub";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("recovered")
                                                                .build()))
                                        .build());
                    }
                };
        storage.reset();
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(recoveryModel)
                        .threadJournalStore((key, rc) -> open())
                        .build()) {
            agent.call(List.of(new UserMessage("continue")), context).block(Duration.ofSeconds(30));
        }
        assertEquals(0, storage.lists);
        assertTrue(storage.values.get(INDEX).version() > versionBefore);
        var expected = full();
        storage.reset();
        var healed = JournalProjection.read(open());
        assertEquals(expected, healed);
        assertEquals(2, storage.segments);
        assertEquals(0, storage.lists);
        assertTrue(healed.activeRuns().isEmpty());
    }

    private static JournalEvent crashEvent(long seq, String type) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "crash-event-" + seq,
                seq,
                1,
                type,
                "crashed-run",
                null,
                true,
                "{}");
    }

    @Test
    void toolCallRunTracksActionsAtFinishAndPreservesPendingFallback() {
        var result =
                Map.of("type", "tool_result", "id", "call-1", "name", "tool", "output", List.of());
        var state = AgentState.builder().build();
        var recorder = new InvocationRecorder(open(), null);
        recorder.start(List.of(), state).block(Duration.ofSeconds(10));
        recorder.append("tool/dispatch", Map.of("toolCallId", "call-1"));
        recorder.append("action/end", Map.of("toolCallId", "call-1", "result", result));
        for (int i = 0; i < 60; i++) {
            recorder.append("model/chunk", Map.of());
        }
        recorder.finish(state, "completed").block(Duration.ofSeconds(10));
        assertTrue(open().head().seq() >= 64);
        assertNotNull(storage.values.get(INDEX));

        var pending = AgentState.builder().build();
        var request = ToolUseBlock.builder().id("call-1").name("tool").input(Map.of()).build();
        pending.contextMutable().add(AssistantMessage.builder().content(request).build());
        long nextSeq = open().head().seq() + 1;
        append(List.of(event(nextSeq, "state/checkpoint", Map.of("stateJson", pending.toJson()))));

        storage.reset();
        var actual = JournalProjection.read(open());
        assertTrue(storage.lists > 0);
        var restored = actual.restore().getContext();
        assertEquals(2, restored.size());
        // Synthetic recovered tool result carries the replay timestamp.
        var expected = full().restore().getContext();
        assertEquals(expected.get(0), restored.get(0));
        assertEquals("recovered_call-1", restored.get(1).getId());
        assertEquals(expected.get(1).getContent(), restored.get(1).getContent());
        assertTrue(actual.uncertainToolCalls().isEmpty());
    }
}
