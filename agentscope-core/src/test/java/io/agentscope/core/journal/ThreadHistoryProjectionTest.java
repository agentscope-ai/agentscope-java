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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ThreadHistoryProjectionTest {
    private static JournalEvent event(long seq, String type, Map<String, Object> data) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "e" + seq,
                seq,
                seq,
                type,
                "run",
                "turn",
                true,
                JsonUtils.getJsonCodec().toJson(data));
    }

    private static Msg msg(String id, MsgRole role, String text) {
        return Msg.builder()
                .id(id)
                .role(role)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static JournalEvent messageEvent(long seq, String type, String id, String text) {
        MsgRole role =
                switch (type) {
                    case "message/assistant", "run/output" -> MsgRole.ASSISTANT;
                    case "tool/result" -> MsgRole.TOOL;
                    default -> MsgRole.USER;
                };
        return event(seq, type, Map.of("message", msg(id, role, text)));
    }

    private static JournalEvent initializedEvent(long seq, Msg... messages) {
        var state = AgentState.builder().build();
        for (Msg message : messages) {
            state.contextMutable().add(message);
        }
        return event(seq, "state/initialized", Map.of("stateJson", state.toJson()));
    }

    private static List<String> ids(List<Msg> messages) {
        var ids = new ArrayList<String>();
        for (Msg message : messages) {
            ids.add(message.getId());
        }
        return ids;
    }

    private static String json(List<Msg> messages) {
        return JsonUtils.getJsonCodec().toJson(messages);
    }

    private static ThreadJournal.Head headOf(long seq, long epoch, String commitId) {
        return new ThreadJournal.Head(
                ThreadJournal.FORMAT_VERSION, seq, epoch, "owner", 1L, commitId);
    }

    private static final class FakeJournal implements ThreadJournal {
        private Head head = headOf(0, 0, null);
        private final List<JournalEvent> events = new ArrayList<>();
        private int scanMetadataCalls;
        private long lastAfter = -1;
        private long lastThrough = -1;
        private long failAfterSeq = Long.MAX_VALUE;

        @Override
        public Head head() {
            return head;
        }

        @Override
        public Iterable<JournalEvent> scanMetadata(long after, long through) {
            scanMetadataCalls++;
            lastAfter = after;
            lastThrough = through;
            var selected = new ArrayList<JournalEvent>();
            for (JournalEvent event : events) {
                if (event.seq() > after && event.seq() <= through) {
                    selected.add(event);
                }
            }
            return () ->
                    new Iterator<JournalEvent>() {
                        private int index;

                        @Override
                        public boolean hasNext() {
                            if (index < selected.size()
                                    && selected.get(index).seq() > failAfterSeq) {
                                throw new JournalException("injected scan failure");
                            }
                            return index < selected.size();
                        }

                        @Override
                        public JournalEvent next() {
                            return selected.get(index++);
                        }
                    };
        }

        @Override
        public Writer acquire(String owner, Duration lease) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void renew(Writer writer, Duration lease) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void release(Writer writer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Head commit(
                Writer writer, String batchId, long expectedSeq, List<JournalEvent> events) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<JournalEvent> readAfter(long after, int limit) {
            throw new UnsupportedOperationException();
        }
    }

    private FakeJournal journalWith(int count, String prefix) {
        var journal = new FakeJournal();
        for (int seq = 1; seq <= count; seq++) {
            journal.events.add(messageEvent(seq, "message/user", "m" + seq, prefix + seq));
        }
        journal.head = headOf(count, 1, "c" + count);
        return journal;
    }

    @Test
    void projectionMatchesTranscriptSemanticsAcrossInitializedRunOutputAndDuplicates() {
        var log = new FakeJournal();
        var events = new ArrayList<JournalEvent>();
        events.add(
                initializedEvent(
                        1,
                        msg("base-u", MsgRole.USER, "baseline user"),
                        msg("base-a", MsgRole.ASSISTANT, "baseline assistant")));
        events.add(messageEvent(2, "message/user", "u1", "first user"));
        events.add(messageEvent(3, "message/assistant", "a1", "first assistant"));
        events.add(messageEvent(4, "tool/result", "t1", "tool output"));
        events.add(event(5, "state/checkpoint", Map.of("stateJson", "{}")));
        events.add(event(6, "model/chunk", Map.of("chunk", "ignored")));
        events.add(event(7, "request/prepared", Map.of("ref", "ignored")));
        events.add(messageEvent(8, "message/user", "u1", "duplicate user ignored"));
        events.add(messageEvent(9, "message/assistant", "a1", "duplicate assistant ignored"));
        events.add(messageEvent(10, "run/output", "a1", "updated assistant via run/output"));
        events.add(messageEvent(11, "run/output", "ro-new", "new run output message"));
        events.add(messageEvent(12, "message/assistant", "a2", "final assistant"));
        log.events.addAll(events);

        var projection = new ThreadHistory.Projection();
        int[] boundaries = {1, 4, 7, 9, 10, 12};
        for (int boundary : boundaries) {
            log.head = headOf(boundary, boundary, "c" + boundary);
            projection.advance(log);
            var transcript = ThreadHistory.transcript(log);
            var snapshot = projection.snapshot();
            assertEquals(transcript.asOfSeq(), snapshot.asOfSeq());
            assertEquals(json(transcript.messages()), json(snapshot.messages()));
            assertEquals(transcript.messages().size(), projection.totalMessages());
        }

        assertEquals(
                List.of("base-u", "base-a", "u1", "a1", "t1", "ro-new", "a2"),
                ids(projection.snapshot().messages()));
        var updated = projection.findMessage("a1").message();
        assertNotNull(updated);
        assertEquals("updated assistant via run/output", text(updated));
        assertEquals("first user", text(projection.findMessage("u1").message()));
    }

    private static String text(Msg message) {
        return message.getContent().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    @Test
    void unchangedHeadHitPerformsZeroScansEvenAcrossLeaseEpochChanges() {
        var log = journalWith(3, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);
        assertEquals(1, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
        assertEquals(3, log.lastThrough);

        log.head = new ThreadJournal.Head(ThreadJournal.FORMAT_VERSION, 3, 9, "other", 999L, "c3");
        projection.advance(log);
        projection.advanceAndSlice(log, 2, null);
        projection.advanceAndFindMessage(log, "m1");
        projection.advanceAndSnapshot(log);
        assertEquals(1, log.scanMetadataCalls);
    }

    @Test
    void incrementalCatchUpScansOnlyDeltaEvents() {
        var log = journalWith(3, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);

        log.events.add(messageEvent(4, "message/user", "m4", "delta 4"));
        log.events.add(messageEvent(5, "message/assistant", "m5", "delta 5"));
        log.head = headOf(5, 2, "c5");
        var slice = projection.advanceAndSlice(log, 2, null);

        assertEquals(2, log.scanMetadataCalls);
        assertEquals(3, log.lastAfter);
        assertEquals(5, log.lastThrough);
        assertEquals(5, slice.asOfSeq());
        assertEquals(5, slice.totalMessages());
        assertEquals(List.of("m4", "m5"), ids(slice.messages()));
    }

    @Test
    void resetDivergentAndNullCommitHeadsRebuildSafely() {
        var log = journalWith(5, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);
        assertEquals(5, projection.asOfSeq());

        log.head = headOf(0, 4, "c0");
        projection.advance(log);
        assertEquals(0, projection.asOfSeq());
        assertEquals(0, projection.totalMessages());
        assertNull(projection.findMessage("m1").message());
        assertEquals(1, log.scanMetadataCalls);

        log.events.clear();
        for (int seq = 1; seq <= 2; seq++) {
            log.events.add(messageEvent(seq, "message/user", "n" + seq, "new " + seq));
        }
        log.head = headOf(2, 5, "n2");
        projection.advance(log);
        assertEquals(2, projection.asOfSeq());
        assertEquals(List.of("n1", "n2"), ids(projection.snapshot().messages()));
        assertEquals(2, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
        assertEquals(2, log.lastThrough);

        // Same seq with a different commitId triggers a full rebuild.
        log.events.clear();
        log.events.add(messageEvent(1, "message/user", "x1", "x"));
        log.events.add(messageEvent(2, "message/user", "x2", "y"));
        log.head = headOf(2, 6, "x2");
        projection.advance(log);
        assertEquals(List.of("x1", "x2"), ids(projection.snapshot().messages()));
        assertEquals(3, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);

        // Null commitId while asOfSeq > 0 triggers a full rebuild, even at the same seq.
        log.events.clear();
        log.events.add(messageEvent(1, "message/user", "z1", "z"));
        log.events.add(messageEvent(2, "message/user", "z2", "w"));
        log.head = headOf(2, 7, null);
        projection.advance(log);
        assertEquals(List.of("z1", "z2"), ids(projection.snapshot().messages()));
        assertEquals(4, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
        assertEquals(2, log.lastThrough);

        // Lower head seq also falls back to a full rebuild.
        log.events.clear();
        log.events.add(messageEvent(1, "message/user", "q1", "q"));
        log.head = headOf(1, 8, "q1");
        projection.advance(log);
        assertEquals(1, projection.asOfSeq());
        assertEquals(List.of("q1"), ids(projection.snapshot().messages()));
        assertEquals(5, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
    }

    @Test
    void midScanFailureLeavesPriorStateIntactAndRetryable() {
        var log = journalWith(3, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);
        String before = json(projection.snapshot().messages());

        log.events.add(messageEvent(4, "message/user", "m4", "delta 4"));
        log.events.add(messageEvent(5, "message/user", "m5", "delta 5"));
        log.head = headOf(5, 2, "c5");
        log.failAfterSeq = 4;
        assertThrows(JournalException.class, () -> projection.advance(log));
        assertEquals(3, projection.asOfSeq());
        assertEquals(before, json(projection.snapshot().messages()));
        assertNull(projection.findMessage("m4").message());

        log.failAfterSeq = Long.MAX_VALUE;
        projection.advance(log);
        assertEquals(5, projection.asOfSeq());
        assertEquals(List.of("m1", "m2", "m3", "m4", "m5"), ids(projection.snapshot().messages()));

        // Failure during a full rebuild also leaves the previous content intact.
        log.events.clear();
        for (int seq = 1; seq <= 5; seq++) {
            log.events.add(messageEvent(seq, "message/user", "r" + seq, "rebuilt " + seq));
        }
        log.head = headOf(5, 3, "r5");
        log.failAfterSeq = 2;
        assertThrows(JournalException.class, () -> projection.advance(log));
        assertEquals(5, projection.asOfSeq());
        assertEquals(List.of("m1", "m2", "m3", "m4", "m5"), ids(projection.snapshot().messages()));

        log.failAfterSeq = Long.MAX_VALUE;
        projection.advance(log);
        assertEquals(List.of("r1", "r2", "r3", "r4", "r5"), ids(projection.snapshot().messages()));
    }

    @Test
    void lookupAndSliceBoundaries() {
        var empty = new ThreadHistory.Projection();
        assertEquals(0, empty.asOfSeq());
        assertEquals(0, empty.totalMessages());
        assertNull(empty.findMessage("m1").message());
        assertEquals(new ThreadHistory.HistorySlice(0, 0, 0, 0, List.of()), empty.slice(2, null));
        assertEquals(new ThreadHistory.HistorySlice(0, 0, 0, -1, List.of()), empty.slice(2, "m1"));

        var log = journalWith(5, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);

        var hit = projection.findMessage("m3");
        assertEquals(5, hit.asOfSeq());
        assertNotNull(hit.message());
        assertEquals("m3", hit.message().getId());
        var miss = projection.findMessage("missing");
        assertEquals(5, miss.asOfSeq());
        assertNull(miss.message());

        var tail = projection.slice(2, null);
        assertEquals(new ThreadHistory.HistorySlice(5, 5, 3, 5, tail.messages()), tail);
        assertEquals(List.of("m4", "m5"), ids(tail.messages()));

        var all = projection.slice(10, null);
        assertEquals(0, all.windowStart());
        assertEquals(5, all.endIndex());
        assertEquals(List.of("m1", "m2", "m3", "m4", "m5"), ids(all.messages()));

        var beforeM3 = projection.slice(2, "m3");
        assertEquals(0, beforeM3.windowStart());
        assertEquals(2, beforeM3.endIndex());
        assertEquals(5, beforeM3.totalMessages());
        assertEquals(List.of("m1", "m2"), ids(beforeM3.messages()));

        var beforeM1 = projection.slice(1, "m1");
        assertEquals(0, beforeM1.endIndex());
        assertTrue(beforeM1.messages().isEmpty());

        var missingAnchor = projection.slice(2, "missing");
        assertEquals(new ThreadHistory.HistorySlice(5, 5, 0, -1, List.of()), missingAnchor);

        var view = projection.advanceAndFindMessage(log, "m2");
        assertEquals(5, view.asOfSeq());
        assertEquals("m2", view.message().getId());
        var slice = projection.advanceAndSlice(log, 2, "m4");
        assertEquals(List.of("m2", "m3"), ids(slice.messages()));
        assertEquals(5, projection.snapshot().asOfSeq());
    }

    @Test
    void incrementBeyondAsOfSeqWithNullCommitIdFallsBackToFullRebuild() {
        var log = journalWith(2, "old-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);

        log.events.add(messageEvent(3, "message/user", "m3", "new 3"));
        log.head = headOf(3, 2, null);
        projection.advance(log);
        assertEquals(2, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
        assertEquals(3, log.lastThrough);
        assertEquals(List.of("m1", "m2", "m3"), ids(projection.snapshot().messages()));

        log.events.add(messageEvent(4, "message/user", "m4", "new 4"));
        log.head = headOf(4, 3, "c4");
        projection.advance(log);
        assertEquals(3, log.scanMetadataCalls);
        assertEquals(0, log.lastAfter);
        assertEquals(4, log.lastThrough);
        assertEquals(List.of("m1", "m2", "m3", "m4"), ids(projection.snapshot().messages()));
    }

    @Test
    void negativeSliceLimitIsRejected() {
        var log = journalWith(3, "text-");
        var projection = new ThreadHistory.Projection();
        projection.advance(log);
        assertThrows(IllegalArgumentException.class, () -> projection.slice(-1, null));
        assertThrows(IllegalArgumentException.class, () -> projection.slice(-1, "m2"));
        assertThrows(
                IllegalArgumentException.class, () -> projection.advanceAndSlice(log, -1, null));
        assertEquals(0, projection.slice(0, null).messages().size());
    }

    @Test
    void concurrentAppendsAndReadersStaySelfConsistent() throws Exception {
        var store = new InMemoryThreadJournalStore();
        var key = new ThreadKey("u", "a", "s", "main");
        var log = store.open(key, null);
        var writer = log.acquire("writer", Duration.ofMinutes(2));
        int total = 120;
        var projection = new ThreadHistory.Projection();
        var failure = new AtomicReference<Throwable>();
        var writerDone = new AtomicBoolean(false);
        var started = new CountDownLatch(1);
        var readerIterations = new java.util.concurrent.atomic.AtomicInteger();

        var writerThread =
                new Thread(
                        () -> {
                            try {
                                started.await();
                                for (int seq = 1; seq <= total; seq++) {
                                    log.commit(
                                            writer,
                                            "b" + seq,
                                            seq - 1,
                                            List.of(
                                                    messageEvent(
                                                            seq,
                                                            "message/user",
                                                            "m" + seq,
                                                            "text " + seq)));
                                    if (seq % 5 == 0) {
                                        Thread.yield();
                                    }
                                }
                            } catch (Throwable error) {
                                failure.compareAndSet(null, error);
                            } finally {
                                writerDone.set(true);
                            }
                        });
        var readers = new ArrayList<Thread>();
        for (int r = 0; r < 3; r++) {
            readers.add(
                    new Thread(
                            () -> {
                                try {
                                    started.await();
                                    do {
                                        var slice = projection.advanceAndSlice(log, 5, null);
                                        assertSlice(slice);
                                        var view = projection.advanceAndFindMessage(log, "m1");
                                        if (view.asOfSeq() == 0) {
                                            assertNull(view.message());
                                        } else {
                                            assertEquals("m1", view.message().getId());
                                            assertEquals("text 1", text(view.message()));
                                        }
                                        var transcript = projection.advanceAndSnapshot(log);
                                        assertSnapshot(transcript);
                                        readerIterations.incrementAndGet();
                                    } while (!writerDone.get());
                                } catch (Throwable error) {
                                    failure.compareAndSet(null, error);
                                }
                            }));
        }
        writerThread.start();
        readers.forEach(Thread::start);
        started.countDown();
        writerThread.join(TimeUnit.SECONDS.toMillis(15));
        assertTrue(!writerThread.isAlive(), "writer finished");
        for (Thread reader : readers) {
            reader.join(TimeUnit.SECONDS.toMillis(15));
            assertTrue(!reader.isAlive(), "reader finished");
        }
        assertTrue(readerIterations.get() >= readers.size(), "readers made progress");
        assertNull(failure.get());
        log.release(writer);

        var finalProjection = projection.advanceAndSnapshot(log);
        assertSnapshot(finalProjection);
        assertEquals(total, finalProjection.asOfSeq());
        assertEquals(total, finalProjection.messages().size());
        assertEquals("m" + total, finalProjection.messages().get(total - 1).getId());
        assertEquals(
                json(ThreadHistory.transcript(log).messages()), json(finalProjection.messages()));
    }

    private static void assertSlice(ThreadHistory.HistorySlice slice) {
        int expected = (int) slice.asOfSeq();
        assertEquals(expected, slice.totalMessages());
        assertEquals(Math.max(0, expected - 5), slice.windowStart());
        assertEquals(expected, slice.endIndex());
        assertEquals(Math.min(5, expected), slice.messages().size());
        for (int i = 0; i < slice.messages().size(); i++) {
            int seq = slice.windowStart() + i + 1;
            assertEquals("m" + seq, slice.messages().get(i).getId());
            assertEquals("text " + seq, text(slice.messages().get(i)));
        }
    }

    private static void assertSnapshot(ThreadHistory.Transcript transcript) {
        int seq = (int) transcript.asOfSeq();
        assertEquals(seq, transcript.messages().size());
        if (seq > 0) {
            assertEquals("m1", transcript.messages().get(0).getId());
            assertEquals("m" + seq, transcript.messages().get(seq - 1).getId());
        }
    }

    @Test
    void queryResultsDoNotShareNestedStateWithCachedMessages() {
        var log = new FakeJournal();
        var nested = Map.<String, Object>of("nested", Map.of("secret", "original"));
        var use = ToolUseBlock.builder().id("call").name("read").input(nested).build();
        var result =
                ToolResultBlock.builder()
                        .id("call")
                        .name("read")
                        .metadata(nested)
                        .output(List.of(TextBlock.builder().text("ok").build()))
                        .build();
        var assistant =
                Msg.builder().id("a").role(MsgRole.ASSISTANT).metadata(nested).content(use).build();
        var tool = Msg.builder().id("t").role(MsgRole.TOOL).content(result).build();
        log.events.add(event(1, "message/assistant", Map.of("message", assistant)));
        log.events.add(event(2, "tool/result", Map.of("message", tool)));
        log.head = headOf(2, 1, "commit");
        var projection = new ThreadHistory.Projection();
        var expected = json(projection.advanceAndSnapshot(log).messages());
        projection.findMessage("a").message().getMetadata().clear();
        ((Map<?, ?>)
                        projection
                                .slice(2, null)
                                .messages()
                                .get(0)
                                .getContentBlocks(ToolUseBlock.class)
                                .get(0)
                                .getInput()
                                .get("nested"))
                .clear();
        ((Map<?, ?>)
                        projection
                                .snapshot()
                                .messages()
                                .get(1)
                                .getContentBlocks(ToolResultBlock.class)
                                .get(0)
                                .getMetadata()
                                .get("nested"))
                .clear();
        var search = projection.advanceAndSearchSnapshot(log);
        ((Map<?, ?>) search.message(0).getMetadata().get("nested")).clear();
        assertEquals(expected, json(projection.advanceAndSnapshot(log).messages()));
        assertEquals(expected, json(List.of(search.message(0), search.message(1))));
        assertEquals(1, log.scanMetadataCalls);
    }

    @Test
    void higherHeadFromAnotherNativeChainRebuildsTheEntireView() {
        var projection = new ThreadHistory.Projection();
        var key = new ThreadKey("u", "a", "s", "main");
        for (int count : List.of(1, 2, 260)) {
            var log = new InMemoryThreadJournalStore().open(key, null);
            var writer = log.acquire("writer", Duration.ofMinutes(1));
            for (int seq = 1; seq <= count; seq++) {
                log.commit(
                        writer,
                        "b" + count + "-" + seq,
                        seq - 1,
                        List.of(
                                messageEvent(
                                        seq, "message/user", "m" + seq, "generation " + count)));
            }
            log.release(writer);
            assertEquals(
                    json(ThreadHistory.transcript(log).messages()),
                    json(projection.advanceAndSnapshot(log).messages()));
        }
    }
}
