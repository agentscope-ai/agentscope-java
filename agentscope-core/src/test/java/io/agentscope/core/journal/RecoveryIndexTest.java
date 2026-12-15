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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.state.TaskRequirement;
import io.agentscope.core.state.TaskVerification;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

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
        var log = open();
        var writer = log.acquire("seed", Duration.ofMinutes(1));
        try {
            log.commit(
                    writer,
                    "batch-" + original.getId() + "-" + log.head().seq(),
                    log.head().seq(),
                    events);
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
        // 补写的工具消息带有回放时的时间戳。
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
}
