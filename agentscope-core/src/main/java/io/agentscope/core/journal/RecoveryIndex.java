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

import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.core.util.MessageUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** 可丢弃的恢复索引。只记录已验证前缀的位置和去重标识，状态始终来自原始提交。 */
final class RecoveryIndex {
    private static final int REFRESH_EVENTS = 64;
    private static final int MAX_TAIL = 256;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final AtomicJournalStorage storage;
    private final String path;
    private final Function<String, AtomicThreadJournal.Commit> readCommit;

    RecoveryIndex(
            AtomicJournalStorage storage,
            String path,
            Function<String, AtomicThreadJournal.Commit> readCommit) {
        this.storage = storage;
        this.path = path;
        this.readCommit = readCommit;
    }

    private record Envelope(String json, String checksum) {}

    private record Point(
            String path,
            long seq,
            String commitId,
            String endEventId,
            long checkpoint,
            Set<String> runs,
            Set<String> turns,
            Set<String> messages,
            boolean actions) {}

    private record Replay(Point point, List<JournalEvent> events) {}

    static JournalProjection read(
            ThreadJournal log,
            String runId,
            String turnId,
            Set<String> messages,
            Consumer<JournalEvent> observer) {
        if (!(log instanceof AtomicThreadJournal nativeLog))
            return JournalProjection.read(log, observer);
        var head = log.head();
        if (head.seq() < REFRESH_EVENTS) {
            return JournalProjection.fold(log, log.scanMetadata(0, head.seq()), observer);
        }
        return nativeLog.recoveryIndex().recover(log, head, runId, turnId, messages, observer);
    }

    private JournalProjection recover(
            ThreadJournal log,
            ThreadJournal.Head head,
            String runId,
            String turnId,
            Set<String> messages,
            Consumer<JournalEvent> observer) {
        var replay = load(head, runId, turnId);
        var point = replay == null ? null : replay.point();
        if (point != null && messages != null) messages.addAll(point.messages());
        var events = replay == null ? log.scanMetadata(0, head.seq()) : replay.events();
        // 只读检查不更新索引。调用启动时已经持有写租约，复用这一遍扫描收集标识。
        if (messages == null || (point != null && head.seq() - point.seq() < REFRESH_EVENTS)) {
            return JournalProjection.fold(log, events, observer);
        }
        var candidate = new Candidate(point);
        var state = JournalProjection.fold(log, events, observer.andThen(candidate::accept));
        if (candidate.completed
                && candidate.eligible
                && state.activeRuns().isEmpty()
                && state.uncertainToolCalls().isEmpty()
                && state.asOfSeq() == head.seq()) {
            save(
                    new Point(
                            path,
                            head.seq(),
                            head.commitId(),
                            candidate.endEventId,
                            candidate.checkpoint,
                            candidate.runs,
                            candidate.turns,
                            messages,
                            candidate.actions));
        }
        return state;
    }

    private static final class Candidate {
        final Set<String> runs = new HashSet<>();
        final Set<String> turns = new HashSet<>();
        boolean eligible = true;
        boolean actions;
        boolean completed;
        long checkpoint;
        String checkpointRun;
        String latestRun;
        String endEventId;

        Candidate(Point previous) {
            if (previous != null) {
                runs.addAll(previous.runs());
                turns.addAll(previous.turns());
                actions = previous.actions();
            }
        }

        void accept(JournalEvent event) {
            if (!JournalEventTypes.BUILTIN.contains(event.type())) eligible = false;
            if (event.executionRunId() != null) runs.add(event.executionRunId());
            if (event.turnId() != null) turns.add(event.turnId());
            if ("action/end".equals(event.type())) actions = true;
            completed = false;
            switch (event.type()) {
                case "run/start" -> {
                    latestRun = event.executionRunId();
                    checkpoint = 0;
                }
                case "state/checkpoint" -> {
                    checkpoint = event.seq();
                    checkpointRun = event.executionRunId();
                }
                case "run/output", "step/end", "step/phase" -> {}
                case "run/end" -> {
                    endEventId = event.eventId();
                    completed =
                            checkpoint > 0
                                    && checkpointRun != null
                                    && checkpointRun.equals(latestRun)
                                    && checkpointRun.equals(event.executionRunId())
                                    && "completed".equals(event.data().get("status"));
                    if (!completed) checkpoint = 0;
                }
                default -> checkpoint = 0;
            }
        }
    }

    private Replay load(ThreadJournal.Head head, String runId, String turnId) {
        try {
            var value = storage.read(path);
            if (value == null) return null;
            var bytes = value.bytes();
            if (bytes.length > MAX_BYTES) return null;
            var codec = JsonUtils.getJsonCodec();
            var envelope =
                    codec.fromJson(new String(bytes, StandardCharsets.UTF_8), Envelope.class);
            if (!checksum(envelope.json()).equals(envelope.checksum())) return null;
            var point = codec.fromJson(envelope.json(), Point.class);
            if (!path.equals(point.path())
                    || point.seq() > head.seq()
                    || point.checkpoint() < 1
                    || point.checkpoint() > point.seq()
                    || head.seq() - point.checkpoint() >= MAX_TAIL
                    || (runId != null && point.runs().contains(runId))
                    || (turnId != null && point.turns().contains(turnId))) return null;
            return suffix(head, point);
        } catch (RuntimeException unavailable) {
            // 损坏的索引不能使正常恢复失败。权威日志的错误仍由完整回放抛出。
            return null;
        }
    }

    private Replay suffix(ThreadJournal.Head head, Point point) {
        var events = new ArrayDeque<JournalEvent>();
        long expected = head.seq();
        String id = head.commitId();
        boolean anchored = false;
        long retainedChars = 0;
        while (expected >= point.checkpoint()) {
            if (id == null) return null;
            var commit = readCommit.apply(id);
            if (!id.equals(checksum(commit.batchId()))
                    || commit.lastSeq() != expected
                    || commit.events().isEmpty()
                    || commit.firstSeq() + commit.events().size() - 1 != expected) return null;
            if (expected == point.seq()) {
                var end = commit.events().get(commit.events().size() - 1);
                anchored = id.equals(point.commitId()) && end.eventId().equals(point.endEventId());
                if (!anchored) return null;
            }
            for (int i = commit.events().size() - 1; i >= 0; i--) {
                var event = commit.events().get(i);
                if (event.seq() != expected--) return null;
                if (event.seq() >= point.checkpoint()) {
                    retainedChars += event.payloadJson().length();
                    if (retainedChars > 32L * 1024 * 1024) return null;
                    events.addFirst(event);
                }
            }
            id = commit.parent();
        }
        if (!anchored || !"state/checkpoint".equals(events.getFirst().type())) return null;
        // 完整回放可能使用早于恢复点的 action/end 补齐未决调用，不能丢弃这类结果。
        if (point.actions()) {
            var latest = events.getFirst();
            for (var event : events) {
                switch (event.type()) {
                    case "state/checkpoint",
                            "state/initialized",
                            "state/restored",
                            "migration/baseline" ->
                            latest = event;
                    default -> {}
                }
            }
            var state = AgentState.fromJsonString((String) latest.data().get("stateJson"));
            if (!MessageUtils.pendingToolUseIds(state.getContext()).isEmpty()) return null;
        }
        return new Replay(point, List.copyOf(events));
    }

    private static String checksum(String json) {
        return AtomicThreadJournal.hash(json.getBytes(StandardCharsets.UTF_8));
    }

    private void save(Point point) {
        try {
            var codec = JsonUtils.getJsonCodec();
            var json = codec.toJson(point);
            if (json.length() > MAX_BYTES) return;
            var bytes =
                    codec.toJson(new Envelope(json, checksum(json)))
                            .getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) return;
            var prior = storage.read(path);
            storage.compareAndSet(path, prior == null ? 0 : prior.version(), bytes);
        } catch (RuntimeException ignored) {
            // 写入失败仅影响下次回放的读取量，不影响已提交日志的可见性。
        }
    }
}
