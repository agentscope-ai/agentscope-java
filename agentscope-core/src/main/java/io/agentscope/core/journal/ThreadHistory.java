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

import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Rebuildable human/history views; context replacement never erases earlier messages. */
public final class ThreadHistory {
    private ThreadHistory() {}

    private static final Set<String> MESSAGE_EVENT_TYPES =
            Set.of("message/user", "message/assistant", "tool/result", "run/output");

    public record Transcript(long asOfSeq, List<Msg> messages) {}

    public record MessageView(long asOfSeq, Msg message) {}

    public record HistorySlice(
            long asOfSeq, int totalMessages, int windowStart, int endIndex, List<Msg> messages) {}

    public static Transcript transcript(ThreadJournal log) {
        var projection = new Projection();
        projection.advance(log);
        return new Transcript(projection.asOfSeq, List.copyOf(projection.orderedMessages));
    }

    private static Msg detached(Msg message) {
        var codec = JsonUtils.getJsonCodec();
        return codec.fromJson(codec.toJson(message), Msg.class);
    }

    /** Stable search window. Only matches requested by the caller need a detached message.
     * @hidden
     */
    public static final class SearchSnapshot {
        private final long asOfSeq;
        private final List<Msg> messages;

        private SearchSnapshot(long asOfSeq, List<Msg> messages) {
            this.asOfSeq = asOfSeq;
            this.messages = List.copyOf(messages);
        }

        public long asOfSeq() {
            return asOfSeq;
        }

        public int size() {
            return messages.size();
        }

        public String contentJson(int index) {
            return JsonUtils.getJsonCodec().toJson(messages.get(index).getContent());
        }

        public Msg message(int index) {
            return detached(messages.get(index));
        }
    }

    /** Shared transcript extraction; ordinary checkpoints never contribute historical messages. */
    static List<Msg> messages(ThreadJournal log, JournalEvent event) {
        if (event.type().equals("state/initialized")) {
            String state = (String) log.materialize(event).data().get("stateJson");
            return state == null ? List.of() : AgentState.fromJsonString(state).getContext();
        }
        if (MESSAGE_EVENT_TYPES.contains(event.type())) {
            Object value = event.data().get("message");
            if (value != null)
                return List.of(JsonUtils.getJsonCodec().convertValue(value, Msg.class));
        }
        return List.of();
    }

    private static void fold(
            List<Msg> ordered, Map<String, Integer> indexById, boolean overwrite, Msg msg) {
        Integer existing = indexById.get(msg.getId());
        if (overwrite) {
            if (existing != null) {
                ordered.set(existing, msg);
            } else {
                indexById.put(msg.getId(), ordered.size());
                ordered.add(msg);
            }
        } else if (existing == null) {
            indexById.put(msg.getId(), ordered.size());
            ordered.add(msg);
        }
    }

    private record PendingMessage(boolean overwrite, Msg message) {}

    private static List<PendingMessage> extract(ThreadJournal log, Iterable<JournalEvent> events) {
        var staged = new ArrayList<PendingMessage>();
        for (var event : events) {
            boolean overwrite = event.type().equals("run/output");
            for (var msg : messages(log, event)) {
                staged.add(new PendingMessage(overwrite, msg));
            }
        }
        return staged;
    }

    /**
     * Incremental, {@code asOfSeq}-consistent transcript projection. Query methods are synchronized
     * on this instance. Returned messages are detached from the cached state. A projection
     * assumes a single monotonically append-only journal; a replaced or forked journal with a higher
     * sequence number must be observed through a new projection (or after a reset to sequence zero).
     */
    public static final class Projection {
        private final List<Msg> orderedMessages = new ArrayList<>();
        private final Map<String, Integer> indexById = new HashMap<>();
        private long asOfSeq;
        private String commitId;

        public Projection() {}

        public synchronized void advance(ThreadJournal log) {
            advanceLocked(log);
        }

        public synchronized MessageView advanceAndFindMessage(ThreadJournal log, String messageId) {
            advanceLocked(log);
            return findMessageLocked(messageId);
        }

        public synchronized HistorySlice advanceAndSlice(
                ThreadJournal log, int limit, String beforeMessageId) {
            if (limit < 0) throw new IllegalArgumentException("limit must be >= 0");
            advanceLocked(log);
            return sliceLocked(limit, beforeMessageId);
        }

        public synchronized Transcript advanceAndSnapshot(ThreadJournal log) {
            advanceLocked(log);
            return snapshotLocked();
        }

        /** @hidden */
        public synchronized SearchSnapshot advanceAndSearchSnapshot(ThreadJournal log) {
            advanceLocked(log);
            return new SearchSnapshot(asOfSeq, orderedMessages);
        }

        public synchronized MessageView findMessage(String messageId) {
            return findMessageLocked(messageId);
        }

        public synchronized HistorySlice slice(int limit, String beforeMessageId) {
            if (limit < 0) throw new IllegalArgumentException("limit must be >= 0");
            return sliceLocked(limit, beforeMessageId);
        }

        public synchronized Transcript snapshot() {
            return snapshotLocked();
        }

        public synchronized long asOfSeq() {
            return asOfSeq;
        }

        public synchronized int totalMessages() {
            return orderedMessages.size();
        }

        private void advanceLocked(ThreadJournal log) {
            var head = log.head();
            long seq = head.seq();
            if (seq == 0) {
                orderedMessages.clear();
                indexById.clear();
                asOfSeq = 0;
                commitId = null;
                return;
            }
            String headCommitId = head.commitId();
            if (seq == asOfSeq && commitId != null && commitId.equals(headCommitId)) {
                return;
            }
            boolean append =
                    seq > asOfSeq && asOfSeq > 0 && commitId != null && headCommitId != null;
            var events = log.scanMetadata(append ? asOfSeq : 0, seq);
            if (append
                    && events instanceof AtomicThreadJournal.Scan scan
                    && !commitId.equals(scan.parent())) {
                append = false;
                events = log.scanMetadata(0, seq);
            }
            var staged = extract(log, events);
            if (!append) {
                orderedMessages.clear();
                indexById.clear();
            }
            for (var pending : staged) {
                fold(orderedMessages, indexById, pending.overwrite(), pending.message());
            }
            asOfSeq = seq;
            commitId = headCommitId;
        }

        private MessageView findMessageLocked(String messageId) {
            Integer index = indexById.get(messageId);
            return new MessageView(
                    asOfSeq, index == null ? null : detached(orderedMessages.get(index)));
        }

        private HistorySlice sliceLocked(int limit, String beforeMessageId) {
            int total = orderedMessages.size();
            int endIndex;
            if (beforeMessageId == null) {
                endIndex = total;
            } else {
                Integer index = indexById.get(beforeMessageId);
                endIndex = index == null ? -1 : index;
            }
            if (endIndex < 0) {
                return new HistorySlice(asOfSeq, total, 0, -1, List.of());
            }
            int windowStart = Math.max(0, endIndex - limit);
            return new HistorySlice(
                    asOfSeq,
                    total,
                    windowStart,
                    endIndex,
                    orderedMessages.subList(windowStart, endIndex).stream()
                            .map(ThreadHistory::detached)
                            .toList());
        }

        private Transcript snapshotLocked() {
            return new Transcript(
                    asOfSeq, orderedMessages.stream().map(ThreadHistory::detached).toList());
        }
    }
}
