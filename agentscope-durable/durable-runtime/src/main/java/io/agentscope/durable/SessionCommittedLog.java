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

import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionActivity;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPhase;
import io.agentscope.durable.store.RecordStore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Storage-side ordered index used by a payload-bearing Session event transport. */
public final class SessionCommittedLog {
    public record Entry(String stream, PublicEvent event) {}

    public record Prune(String stream, long through) {}

    public record Published(PublicEvent event, PublicEvent threadEvent) {}

    private record Stored(String stream, long offset, PublicEvent event) {}

    public static final class Head {
        public long sequence;
        public long retained;
        public String retainedCursor;
        public Map<String, Long> offsets = new TreeMap<>();
        public Map<String, SessionActivity> activity = new TreeMap<>();
    }

    private SessionCommittedLog() {}

    public static String key(SessionKey session) {
        return "committed-session-events:" + DurableJson.hash(session);
    }

    private static Head head(RecordStore.Transaction tx) {
        var value = tx.get("");
        return value == null ? null : DurableJson.convert(value, Head.class);
    }

    static boolean exists(RecordStore.Transaction tx) {
        return head(tx) != null;
    }

    public static List<Published> append(RecordStore.Transaction tx, List<Entry> entries) {
        if (entries.isEmpty()) return List.of();
        var first = entries.get(0);
        var head = head(tx);
        if (head == null) {
            // A Session that predates application of this storage mode keeps its existing history.
            if (!first.stream().isEmpty() || !"1".equals(first.event().sequence()))
                return List.of();
            head = new Head();
        }
        var events = new ArrayList<Published>();
        for (var entry : entries) {
            var raw = entry.event();
            long offset = Long.parseLong(raw.sequence());
            if (offset != head.offsets.getOrDefault(entry.stream(), 0L) + 1)
                throw new DurableException(
                        DurableException.Code.CONFLICT, "Session committed event index has a gap");
            head.offsets.put(entry.stream(), offset);
            String type = raw.type();
            String thread = raw.threadId();
            var data = raw.data();
            if ("thread.activity_changed".equals(type)) {
                var previous = activity(head.activity.values());
                head.activity.put(entry.stream(), DurableJson.convert(data, SessionActivity.class));
                var next = activity(head.activity.values());
                if (!next.equals(previous)) {
                    type = "session.activity_changed";
                    thread = null;
                    data = DurableJson.value(next);
                }
            }
            long sequence = ++head.sequence;
            var event =
                    new PublicEvent(
                            raw.schemaVersion(),
                            raw.eventId(),
                            raw.session(),
                            thread,
                            raw.turnId(),
                            raw.runId(),
                            raw.stepId(),
                            Long.toString(sequence),
                            SessionEventCursor.encode(raw.session(), head.offsets),
                            raw.occurredAt(),
                            type,
                            data);
            tx.put(part(sequence), DurableJson.value(new Stored(entry.stream(), offset, event)));
            tx.put(source(entry.stream(), offset), DurableJson.value(sequence));
            events.add(new Published(event, entry.stream().isEmpty() ? null : raw));
        }
        tx.put("", DurableJson.value(head));
        return events;
    }

    public static void prune(RecordStore.Transaction tx, List<Prune> prunes) {
        if (prunes.isEmpty()) return;
        var head = head(tx);
        if (head == null) return;
        long through = head.retained;
        for (var prune : prunes) {
            var sequence = tx.get(source(prune.stream(), prune.through()));
            if (sequence != null) through = Math.max(through, sequence.longValue());
        }
        if (through == head.retained) return;
        for (long sequence = head.retained + 1; sequence <= through; sequence++) {
            var value = read(tx, sequence);
            tx.put(source(value.stream(), value.offset()), null);
            tx.put(part(sequence), null);
            head.retainedCursor = value.event().cursor();
        }
        head.retained = through;
        tx.put("", DurableJson.value(head));
    }

    static EventPage page(
            RecordStore.Transaction tx,
            SessionKey session,
            String cursor,
            int limit,
            boolean reverse) {
        var head = head(tx);
        if (head == null) return null;
        String high = SessionEventCursor.encode(session, head.offsets);
        long position =
                cursor == null
                        ? (reverse ? head.sequence + 1 : 0)
                        : position(tx, session, head, cursor);
        if (!reverse && position < head.retained
                || reverse && cursor != null && head.retained > 0 && position - 1 <= head.retained)
            throw expired();
        var events = new ArrayList<PublicEvent>();
        if (reverse) {
            for (long i = position - 1; i > head.retained && events.size() < limit; i--)
                events.add(read(tx, i).event());
        } else {
            var parts = tx.parts("ordered:", part(position), limit);
            parts.forEach(
                    value -> events.add(DurableJson.convert(value.value(), Stored.class).event()));
        }
        String scanned =
                events.isEmpty()
                        ? cursor == null ? SessionEventCursor.encode(session, Map.of()) : cursor
                        : events.get(events.size() - 1).cursor();
        String sequence =
                events.isEmpty()
                        ? Long.toString(reverse && cursor == null ? 0 : position)
                        : events.get(events.size() - 1).sequence();
        return new EventPage(events, scanned, high, sequence, Long.toString(head.sequence));
    }

    private static long position(
            RecordStore.Transaction tx, SessionKey session, Head head, String cursor) {
        try {
            var fields = SessionEventCursor.decode(session, cursor).fields();
            long position = 0;
            while (fields.hasNext()) {
                var value = fields.next();
                long offset = value.getValue().longValue();
                if (!value.getValue().isIntegralNumber()
                        || !value.getValue().canConvertToLong()
                        || offset <= 0
                        || offset > head.offsets.getOrDefault(value.getKey(), 0L))
                    throw new IllegalArgumentException();
                position = Math.addExact(position, offset);
            }
            if (position < head.retained) throw expired();
            String expected =
                    position == 0
                            ? SessionEventCursor.encode(session, Map.of())
                            : position == head.retained
                                    ? head.retainedCursor
                                    : read(tx, position).event().cursor();
            if (!cursor.equals(expected)) throw new IllegalArgumentException();
            return position;
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid Session event cursor");
        }
    }

    private static DurableException expired() {
        return new DurableException(
                DurableException.Code.CURSOR_EXPIRED, "Cursor expired; load a snapshot");
    }

    private static Stored read(RecordStore.Transaction tx, long sequence) {
        return DurableJson.convert(tx.get(part(sequence)), Stored.class);
    }

    private static String part(long sequence) {
        return "ordered:" + String.format(Locale.ROOT, "%020d", sequence);
    }

    private static String source(String stream, long offset) {
        return "source:" + DurableJson.hash(stream) + ":" + offset;
    }

    static SessionActivity activity(Collection<SessionActivity> states) {
        var pending = new TreeSet<String>();
        boolean exhausted = false;
        for (var state : states) {
            if (state.phase() == SessionPhase.RUNNING)
                return new SessionActivity(SessionPhase.RUNNING, List.of());
            pending.addAll(state.interactionIds());
            exhausted |= state.phase() == SessionPhase.RETRIES_EXHAUSTED;
        }
        if (!pending.isEmpty())
            return new SessionActivity(SessionPhase.REQUIRES_ACTION, List.copyOf(pending));
        return new SessionActivity(
                exhausted ? SessionPhase.RETRIES_EXHAUSTED : SessionPhase.IDLE, List.of());
    }
}
