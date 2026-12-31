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

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.core.util.MessageUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Disposable recovery index storing verified prefix boundaries and deduplication IDs; state still
 * comes from committed records.
 */
final class RecoveryIndex {
    // Use a fixed JSON codec so application serialization settings such as NON_EMPTY never drop
    // empty ID sets.
    private static final JacksonJsonCodec INDEX_CODEC = new JacksonJsonCodec();
    private static final int MIN_INDEX_EVENTS = 64;
    private static final int MAX_TAIL_COMMITS = 64;
    private static final int MAX_TAIL_EVENTS = 16_384;
    private static final long MAX_TAIL_CHARS = 32L * 1024 * 1024;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final AtomicJournalStorage storage;
    private final String path;
    private final Function<String, AtomicThreadJournal.Commit> readCommit;
    private final Function<String, String> boundaryHashFor;

    RecoveryIndex(
            AtomicJournalStorage storage,
            String path,
            Function<String, AtomicThreadJournal.Commit> readCommit,
            Function<String, String> boundaryHashFor) {
        this.storage = storage;
        this.path = path;
        this.readCommit = readCommit;
        this.boundaryHashFor = boundaryHashFor;
    }

    record Opening(JournalProjection projection, Tracker tracker) {}

    private record Envelope(String json, String checksum) {}

    private record Point(
            String path,
            long seq,
            String commitId,
            String boundaryHash,
            long checkpoint,
            Set<String> runs,
            Set<String> turns,
            Set<String> messages,
            Boolean actions) {}

    private record Replay(
            Point point, List<JournalEvent> events, AtomicThreadJournal.Commit headCommit) {}

    static JournalProjection read(ThreadJournal log) {
        if (!(log instanceof AtomicThreadJournal nativeLog))
            return JournalProjection.read(log, event -> {});
        var head = log.head();
        if (head.seq() < MIN_INDEX_EVENTS) {
            return JournalProjection.fold(log, log.scanMetadata(0, head.seq()), event -> {});
        }
        var replay = nativeLog.recoveryIndex().load(head, null, null);
        var events = replay == null ? log.scanMetadata(0, head.seq()) : replay.events();
        return JournalProjection.fold(log, events, event -> {});
    }

    static Opening open(
            ThreadJournal log,
            String runId,
            String turnId,
            Set<String> recordedMessages,
            Consumer<JournalEvent> observer) {
        if (!(log instanceof AtomicThreadJournal nativeLog))
            return new Opening(JournalProjection.read(log, observer), null);
        return nativeLog
                .recoveryIndex()
                .recover(log, log.head(), runId, turnId, recordedMessages, observer);
    }

    private Opening recover(
            ThreadJournal log,
            ThreadJournal.Head head,
            String runId,
            String turnId,
            Set<String> messages,
            Consumer<JournalEvent> observer) {
        var candidate = new Candidate(null);
        if (head.seq() < MIN_INDEX_EVENTS) {
            var state =
                    JournalProjection.fold(
                            log,
                            log.scanMetadata(0, head.seq()),
                            observer.andThen(candidate::accept));
            return new Opening(state, new Tracker(log, head, 0, state, candidate, messages));
        }
        var replay = load(head, runId, turnId);
        var point = replay == null ? null : replay.point();
        if (point != null && messages != null) messages.addAll(point.messages());
        // Startup holds a writer lease, so collect deduplication IDs during the same metadata pass.
        candidate = new Candidate(point);
        var events = replay == null ? log.scanMetadata(0, head.seq()) : replay.events();
        var state = JournalProjection.fold(log, events, observer.andThen(candidate::accept));
        long publishedSeq = point == null ? 0 : point.seq();
        if ((point == null || head.seq() > point.seq())
                && isPublishable(
                        head,
                        state.asOfSeq(),
                        candidate,
                        state.activeRuns(),
                        state.uncertainToolCalls())) {
            String boundary = replay == null ? null : boundaryHash(replay.headCommit());
            if (save(head, boundary, candidate, messages)) publishedSeq = head.seq();
        }
        return new Opening(state, new Tracker(log, head, publishedSeq, state, candidate, messages));
    }

    private static boolean isPublishable(
            ThreadJournal.Head head,
            long asOfSeq,
            Candidate candidate,
            Set<String> activeRuns,
            Set<String> uncertainToolCalls) {
        return head != null
                && head.commitId() != null
                && candidate.completed
                && candidate.eligible
                && activeRuns.isEmpty()
                && uncertainToolCalls.isEmpty()
                && asOfSeq == head.seq();
    }

    final class Tracker {
        private final ThreadJournal log;
        private final Candidate candidate;
        private final Set<String> messages;
        private final Set<String> activeRuns;
        private final Set<String> uncertainToolCalls;
        private ThreadJournal.Head lastHead;
        private long asOfSeq;
        private long publishedSeq;

        private Tracker(
                ThreadJournal log,
                ThreadJournal.Head initialHead,
                long publishedSeq,
                JournalProjection initialState,
                Candidate candidate,
                Set<String> messages) {
            this.log = log;
            this.lastHead = initialHead;
            this.publishedSeq = publishedSeq;
            this.asOfSeq = initialState.asOfSeq();
            this.candidate = candidate;
            this.messages = messages == null ? new HashSet<>() : new HashSet<>(messages);
            this.activeRuns = new LinkedHashSet<>(initialState.activeRuns());
            this.uncertainToolCalls = new LinkedHashSet<>(initialState.uncertainToolCalls());
        }

        void onCommit(ThreadJournal.Head head, List<JournalEvent> batch) {
            try {
                if (!candidate.eligible || batch == null || batch.isEmpty()) return;
                for (var event : batch) {
                    if (event.seq() != asOfSeq + 1) {
                        candidate.eligible = false;
                        return;
                    }
                    candidate.accept(event);
                    switch (event.type()) {
                        case "run/start" -> activeRuns.add(event.executionRunId());
                        case "run/end" -> activeRuns.remove(event.executionRunId());
                        case "tool/dispatch" ->
                                uncertainToolCalls.add((String) event.data().get("toolCallId"));
                        case "action/end" -> {
                            var data = event.data();
                            if (data.get("result") != null) {
                                String id = (String) data.get("toolCallId");
                                var result =
                                        JsonUtils.getJsonCodec()
                                                .convertValue(
                                                        data.get("result"), ToolResultBlock.class);
                                if (result.hasUnknownOutcome()
                                        || (uncertainToolCalls.contains(id)
                                                && result.getState()
                                                        == ToolResultState.INTERRUPTED)) {
                                    uncertainToolCalls.add(id);
                                } else {
                                    uncertainToolCalls.remove(id);
                                }
                            }
                        }
                        case "recovery/applied" -> {
                            var data = event.data();
                            if (data.get("interruptedRuns") instanceof List<?> ids)
                                ids.forEach(activeRuns::remove);
                            if (data.get("resolvedToolCallIds") instanceof List<?> ids)
                                ids.forEach(uncertainToolCalls::remove);
                        }
                        default -> {}
                    }
                    for (var message : ThreadHistory.messages(log, event)) {
                        messages.add(message.getId());
                    }
                    asOfSeq = event.seq();
                }
                if (head == null || head.seq() != asOfSeq) {
                    candidate.eligible = false;
                    return;
                }
                lastHead = head;
            } catch (RuntimeException ignored) {
                candidate.eligible = false;
            }
        }

        void publishIfEligible() {
            if (lastHead == null
                    || lastHead.seq() < MIN_INDEX_EVENTS
                    || lastHead.seq() <= publishedSeq) return;
            if (!isPublishable(lastHead, asOfSeq, candidate, activeRuns, uncertainToolCalls))
                return;
            if (save(lastHead, null, candidate, messages)) publishedSeq = lastHead.seq();
        }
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
            var envelope =
                    INDEX_CODEC.fromJson(new String(bytes, StandardCharsets.UTF_8), Envelope.class);
            if (!checksum(envelope.json()).equals(envelope.checksum())) return null;
            var point = INDEX_CODEC.fromJson(envelope.json(), Point.class);
            if (!path.equals(point.path())
                    || point.commitId() == null
                    || point.boundaryHash() == null
                    || point.actions() == null
                    || point.seq() < MIN_INDEX_EVENTS
                    || point.seq() > head.seq()
                    || point.checkpoint() < 1
                    || point.checkpoint() > point.seq()
                    || head.seq() - point.checkpoint() >= MAX_TAIL_EVENTS
                    || !validIds(point.runs())
                    || point.runs().isEmpty()
                    || !validIds(point.turns())
                    || !validIds(point.messages())
                    || (runId != null && point.runs().contains(runId))
                    || (turnId != null && point.turns().contains(turnId))) return null;
            return suffix(head, point);
        } catch (RuntimeException unavailable) {
            // A corrupt or unreadable index must never fail recovery; authoritative log errors
            // still surface on full replay.
            return null;
        }
    }

    private static boolean validIds(Set<String> ids) {
        return ids != null && ids.stream().noneMatch(id -> id == null || id.isBlank());
    }

    private Replay suffix(ThreadJournal.Head head, Point point) {
        var events = new ArrayDeque<JournalEvent>();
        long expected = head.seq();
        String id = head.commitId();
        AtomicThreadJournal.Commit headCommit = null;
        boolean anchored = false;
        long retainedChars = 0;
        int commits = 0;
        while (expected >= point.checkpoint()) {
            if (++commits > MAX_TAIL_COMMITS || id == null) return null;
            var commit = readCommit.apply(id);
            if (!id.equals(checksum(commit.batchId()))
                    || commit.lastSeq() != expected
                    || commit.events().isEmpty()
                    || commit.firstSeq() + commit.events().size() - 1 != expected) return null;
            if (expected == head.seq()) headCommit = commit;
            if (expected == point.seq()) {
                var end = commit.events().get(commit.events().size() - 1);
                anchored =
                        id.equals(point.commitId())
                                && boundaryHash(commit).equals(point.boundaryHash())
                                && point.runs().contains(end.executionRunId())
                                && (end.turnId() == null || point.turns().contains(end.turnId()));
                if (!anchored) return null;
            }
            for (int i = commit.events().size() - 1; i >= 0; i--) {
                var event = commit.events().get(i);
                if (event.seq() != expected--) return null;
                if (event.seq() >= point.checkpoint()) {
                    retainedChars += event.payloadJson().length();
                    if (retainedChars > MAX_TAIL_CHARS) return null;
                    events.addFirst(event);
                }
            }
            id = commit.parent();
        }
        if (!anchored || !"state/checkpoint".equals(events.getFirst().type())) return null;
        // Full replay can still resolve pending tool calls with earlier action/end facts, so fall
        // back rather than dropping them.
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
        return new Replay(point, List.copyOf(events), headCommit);
    }

    private static String checksum(String json) {
        return AtomicThreadJournal.hash(json.getBytes(StandardCharsets.UTF_8));
    }

    static String boundaryHash(String parent, String hash) {
        // commitId only identifies the batch; bind its immediate parent and verified event digest.
        return checksum(parent + ":" + hash);
    }

    private static String boundaryHash(AtomicThreadJournal.Commit commit) {
        return boundaryHash(commit.parent(), commit.hash());
    }

    private boolean save(
            ThreadJournal.Head head,
            String boundaryHash,
            Candidate candidate,
            Set<String> messages) {
        try {
            if (head == null || head.commitId() == null) return false;
            // Reuse the verified or just-committed boundary hash; fall back to reading the head
            // commit only when needed.
            String boundary =
                    boundaryHash != null ? boundaryHash : boundaryHashFor.apply(head.commitId());
            var point =
                    new Point(
                            path,
                            head.seq(),
                            head.commitId(),
                            boundary,
                            candidate.checkpoint,
                            candidate.runs,
                            candidate.turns,
                            messages == null ? Set.of() : messages,
                            candidate.actions);
            var json = INDEX_CODEC.toJson(point);
            if (json.length() > MAX_BYTES) return false;
            var bytes =
                    INDEX_CODEC
                            .toJson(new Envelope(json, checksum(json)))
                            .getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) return false;
            var prior = storage.read(path);
            return storage.compareAndSet(path, prior == null ? 0 : prior.version(), bytes);
        } catch (RuntimeException ignored) {
            // Best-effort write: index persistence failures only affect future read cost, never
            // committed visibility.
            return false;
        }
    }
}
