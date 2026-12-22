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
package io.agentscope.harness.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ThreadHistoryToolIncrementalTest {
    @TempDir Path directory;

    private final RuntimeContext rc = RuntimeContext.builder().userId("u").build();
    private final ThreadKey key = new ThreadKey("u", "agent-a", "session-1", "main");

    private ThreadJournalStore baseStore() {
        return new WorkspaceThreadJournalStore(new LocalFilesystem(directory));
    }

    private static ThreadKey threadKey(String sessionId) {
        return new ThreadKey("u", "agent-a", sessionId, "main");
    }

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

    private static List<JournalEvent> numberedMessages(
            long firstSeq, int count, String textPrefix) {
        var events = new ArrayList<JournalEvent>();
        for (int i = 0; i < count; i++) {
            long seq = firstSeq + i;
            String type = seq % 2 == 0 ? "message/assistant" : "message/user";
            events.add(messageEvent(seq, type, "m" + seq, textPrefix + seq));
        }
        return events;
    }

    private static List<JournalEvent> historyFixtureEvents() {
        var events = new ArrayList<JournalEvent>();
        var state = AgentState.builder().build();
        state.contextMutable().add(msg("init-1", MsgRole.USER, "needle baseline initialized"));
        long seq = 1;
        events.add(event(seq, "state/initialized", Map.of("stateJson", state.toJson())));
        for (int i = 1; i <= 43; i++) {
            seq++;
            events.add(
                    messageEvent(
                            seq,
                            i % 2 == 0 ? "message/assistant" : "message/user",
                            "m" + i,
                            "needle message " + i));
            if (i == 5) {
                seq++;
                events.add(messageEvent(seq, "message/user", "m3", "needle duplicate ignored"));
            } else if (i == 10) {
                seq++;
                events.add(messageEvent(seq, "run/output", "m4", "needle updated message 4"));
            } else if (i == 12) {
                seq++;
                events.add(event(seq, "model/chunk", Map.of("chunk", "needle noise")));
            }
        }
        return events;
    }

    private void seed(ThreadJournalStore store, ThreadKey threadKey, List<JournalEvent> events) {
        seed(store, threadKey, rc, events);
    }

    private void seed(
            ThreadJournalStore store,
            ThreadKey threadKey,
            RuntimeContext context,
            List<JournalEvent> events) {
        var log = store.open(threadKey, context);
        var writer = log.acquire("seed", Duration.ofMinutes(5));
        try {
            int index = 0;
            int batch = 0;
            while (index < events.size()) {
                int end = Math.min(events.size(), index + 10);
                var chunk = events.subList(index, end);
                log.commit(writer, "seed-" + (batch++), chunk.get(0).seq() - 1, chunk);
                index = end;
            }
        } finally {
            log.release(writer);
        }
    }

    private void append(ThreadJournalStore store, ThreadKey threadKey, List<JournalEvent> events) {
        append(store, threadKey, rc, events);
    }

    private void append(
            ThreadJournalStore store,
            ThreadKey threadKey,
            RuntimeContext context,
            List<JournalEvent> events) {
        var log = store.open(threadKey, context);
        var writer = log.acquire("append", Duration.ofMinutes(5));
        try {
            int index = 0;
            int batch = 0;
            while (index < events.size()) {
                int end = Math.min(events.size(), index + 10);
                var chunk = events.subList(index, end);
                log.commit(writer, "append-" + (batch++), chunk.get(0).seq() - 1, chunk);
                index = end;
            }
        } finally {
            log.release(writer);
        }
    }

    private static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    private static String textOf(Msg message) {
        return message.getContent().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    private static String success(ToolResultBlock result) {
        assertEquals(ToolResultState.SUCCESS, result.getState(), text(result));
        return text(result);
    }

    private String baselineHistory(
            ThreadJournalStore store,
            String sessionId,
            Integer lastN,
            String messageId,
            String beforeMessageId) {
        return text(
                new ThreadHistoryTool(store)
                        .threadHistory(
                                rc, "agent-a", sessionId, null, lastN, messageId, beforeMessageId));
    }

    private static ThreadJournalStore spying(
            ThreadJournalStore delegate, List<ThreadJournal> opened) {
        ThreadJournalStore spyStore = spy(delegate);
        doAnswer(
                        invocation -> {
                            ThreadJournal real = (ThreadJournal) invocation.callRealMethod();
                            ThreadJournal spyJournal = spy(real);
                            opened.add(spyJournal);
                            return spyJournal;
                        })
                .when(spyStore)
                .open(any(), any());
        return spyStore;
    }

    private static List<long[]> scanRanges(List<ThreadJournal> opened) {
        var ranges = new ArrayList<long[]>();
        for (ThreadJournal journal : opened) {
            for (var invocation : mockingDetails(journal).getInvocations()) {
                if (invocation.getMethod().getName().equals("scanMetadata")) {
                    ranges.add(
                            new long[] {
                                (Long) invocation.getArgument(0), (Long) invocation.getArgument(1)
                            });
                }
            }
        }
        return ranges;
    }

    private static long scanCount(List<ThreadJournal> opened) {
        return opened.stream()
                .mapToLong(
                        journal ->
                                mockingDetails(journal).getInvocations().stream()
                                        .filter(
                                                invocation ->
                                                        invocation
                                                                .getMethod()
                                                                .getName()
                                                                .equals("scanMetadata"))
                                        .count())
                .sum();
    }

    private static void assertScanRanges(List<ThreadJournal> opened, long... expected) {
        var ranges = scanRanges(opened);
        assertEquals(expected.length / 2, ranges.size(), "scan ranges: " + ranges.size());
        for (int i = 0; i < ranges.size(); i++) {
            assertEquals(expected[i * 2], ranges.get(i)[0], "after #" + i);
            assertEquals(expected[i * 2 + 1], ranges.get(i)[1], "through #" + i);
        }
    }

    @Test
    void cachedToolMatchesFullReplayAcrossQueriesAndSearchPagination() throws Exception {
        var store = baseStore();
        seed(store, key, historyFixtureEvents());

        var transcript = ThreadHistory.transcript(store.open(key, rc));
        assertEquals(47, transcript.asOfSeq());
        assertEquals(44, transcript.messages().size());
        assertEquals("init-1", transcript.messages().get(0).getId());
        assertEquals("m1", transcript.messages().get(1).getId());
        assertEquals("m4", transcript.messages().get(4).getId());
        assertEquals("m5", transcript.messages().get(5).getId());
        assertTrue(textOf(transcript.messages().get(4)).contains("updated message 4"));

        var cached = new ThreadHistoryTool(store);
        var first = cached.threadHistory(rc, "agent-a", "session-1", null, 20);
        String firstText = success(first);
        assertEquals(baselineHistory(store, "session-1", 20, null, null), firstText);
        assertEquals(
                firstText, success(cached.threadHistory(rc, "agent-a", "session-1", null, 20)));

        var hit = cached.threadHistory(rc, "agent-a", "session-1", null, null, "m4");
        assertEquals(baselineHistory(store, "session-1", null, "m4", null), success(hit));
        assertTrue(text(hit).contains("updated message 4"));
        var miss = cached.threadHistory(rc, "agent-a", "session-1", null, null, "nope");
        var baselineMiss =
                new ThreadHistoryTool(store)
                        .threadHistory(rc, "agent-a", "session-1", null, null, "nope");
        assertEquals(baselineMiss.getState(), miss.getState());
        assertEquals(text(baselineMiss), text(miss));

        String anchor = null;
        var collected = new ArrayList<String>();
        int pages = 0;
        while (true) {
            var page = cached.threadHistory(rc, "agent-a", "session-1", null, 15, null, anchor);
            String pageText = success(page);
            assertEquals(baselineHistory(store, "session-1", 15, null, anchor), pageText);
            Map<?, ?> parsed = JsonUtils.getJsonCodec().fromJson(pageText, Map.class);
            var pageIds = new ArrayList<String>();
            for (Object entry : (List<?>) parsed.get("messages")) {
                pageIds.add((String) ((Map<?, ?>) entry).get("id"));
            }
            collected.addAll(0, pageIds);
            pages++;
            anchor = (String) parsed.get("nextBeforeMessageId");
            if (!Boolean.TRUE.equals(parsed.get("hasMore"))) break;
            assertTrue(pages < 10);
        }
        assertTrue(pages > 1);
        assertEquals(transcript.messages().stream().map(Msg::getId).toList(), collected);

        var badAnchor =
                cached.threadHistory(rc, "agent-a", "session-1", null, 15, null, "missing-anchor");
        var baselineBadAnchor =
                new ThreadHistoryTool(store)
                        .threadHistory(
                                rc, "agent-a", "session-1", null, 15, null, "missing-anchor");
        assertEquals(baselineBadAnchor.getState(), badAnchor.getState());
        assertEquals(text(baselineBadAnchor), text(badAnchor));

        for (int offset = 0; offset <= 40; offset += 10) {
            String cachedJson =
                    success(cached.threadSearch(rc, "needle", "agent-a", 10, null, offset));
            String baselineJson =
                    text(
                            new ThreadHistoryTool(store)
                                    .threadSearch(rc, "needle", "agent-a", 10, null, offset));
            assertEquals(baselineJson, cachedJson);
        }

        long nextSeq = transcript.asOfSeq() + 1;
        append(store, key, numberedMessages(nextSeq, 3, "needle appended "));
        var afterAppend = cached.threadHistory(rc, "agent-a", "session-1", null, 20);
        String afterAppendText = success(afterAppend);
        assertEquals(baselineHistory(store, "session-1", 20, null, null), afterAppendText);
        Map<?, ?> appended = JsonUtils.getJsonCodec().fromJson(afterAppendText, Map.class);
        assertEquals(50L, ((Number) appended.get("asOfSeq")).longValue());
        assertEquals(47L, ((Number) appended.get("totalMessages")).longValue());
        assertEquals(
                text(
                        new ThreadHistoryTool(store)
                                .threadSearch(rc, "needle", "agent-a", 10, null, 40)),
                success(cached.threadSearch(rc, "needle", "agent-a", 10, null, 40)));
    }

    @Test
    void toolReusesCacheAndScansOnlyDeltasOnLocalJournalStorage() throws Exception {
        var base = baseStore();
        seed(base, key, numberedMessages(1, 30, "needle item "));
        var opened = new ArrayList<ThreadJournal>();
        var store = spying(base, opened);
        var tool = new ThreadHistoryTool(store);

        String first = success(tool.threadHistory(rc, "agent-a", "session-1", null, 20));
        assertEquals(1, scanCount(opened));
        assertScanRanges(opened, 0, 30);

        assertEquals(first, success(tool.threadHistory(rc, "agent-a", "session-1", null, 20)));
        assertEquals(1, scanCount(opened));

        var leaseLog = base.open(key, rc);
        var writer = leaseLog.acquire("lease-churn", Duration.ofMinutes(1));
        leaseLog.release(writer);
        assertEquals(first, success(tool.threadHistory(rc, "agent-a", "session-1", null, 20)));
        assertEquals(1, scanCount(opened));

        String message = success(tool.threadHistory(rc, "agent-a", "session-1", null, null, "m10"));
        assertTrue(message.contains("needle item 10"));
        assertEquals(1, scanCount(opened));
        assertEquals(30L, tool.cachedMessageCount());

        String anchor = null;
        for (int page = 0; page < 3; page++) {
            String pageText =
                    success(tool.threadHistory(rc, "agent-a", "session-1", null, 10, null, anchor));
            anchor =
                    (String)
                            JsonUtils.getJsonCodec()
                                    .fromJson(pageText, Map.class)
                                    .get("nextBeforeMessageId");
        }
        assertEquals(1, scanCount(opened));

        String search = success(tool.threadSearch(rc, "needle", "agent-a", 5));
        assertTrue(search.contains("needle item 1"));
        assertTrue(search.contains("\"messageId\":\"m1\""));
        assertEquals(1, scanCount(opened));

        append(base, key, numberedMessages(31, 3, "needle item "));
        String afterAppend = success(tool.threadHistory(rc, "agent-a", "session-1", null, 20));
        assertEquals(2, scanCount(opened));
        assertScanRanges(opened, 0, 30, 30, 33);
        Map<?, ?> parsed = JsonUtils.getJsonCodec().fromJson(afterAppend, Map.class);
        assertEquals(33L, ((Number) parsed.get("asOfSeq")).longValue());
        assertEquals(33L, ((Number) parsed.get("totalMessages")).longValue());

        success(tool.threadHistory(rc, "agent-a", "session-1", null, 20));
        success(tool.threadSearch(rc, "needle", "agent-a", 5));
        assertEquals(2, scanCount(opened));
    }

    @Test
    void lruEvictsLeastRecentlyUsedThreadWhenThreadCeilingExceeded() throws Exception {
        var base = baseStore();
        var keyA = threadKey("s-a");
        var keyB = threadKey("s-b");
        var keyC = threadKey("s-c");
        seed(base, keyA, numberedMessages(1, 1, "a "));
        seed(base, keyB, numberedMessages(1, 1, "b "));
        seed(base, keyC, numberedMessages(1, 1, "c "));
        var opened = new ArrayList<ThreadJournal>();
        var tool = new ThreadHistoryTool(spying(base, opened), 2, 1_000);

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(1, scanCount(opened));
        success(tool.threadHistory(rc, "agent-a", "s-b", null, 5));
        assertEquals(2, scanCount(opened));
        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(2, scanCount(opened));
        assertEquals(Set.of(keyA, keyB), tool.cachedThreadKeys());

        success(tool.threadHistory(rc, "agent-a", "s-c", null, 5));
        assertEquals(3, scanCount(opened));
        assertEquals(Set.of(keyA, keyC), tool.cachedThreadKeys());
        assertEquals(2L, tool.cachedMessageCount());

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(3, scanCount(opened));
        success(tool.threadHistory(rc, "agent-a", "s-b", null, 5));
        assertEquals(4, scanCount(opened));
        assertEquals(Set.of(keyA, keyB), tool.cachedThreadKeys());
    }

    @Test
    void lruEvictsEldestThreadWhenMessageCeilingExceeded() throws Exception {
        var base = baseStore();
        var keyA = threadKey("s-a");
        var keyB = threadKey("s-b");
        seed(base, keyA, numberedMessages(1, 2, "a "));
        seed(base, keyB, numberedMessages(1, 2, "b "));
        var opened = new ArrayList<ThreadJournal>();
        var tool = new ThreadHistoryTool(spying(base, opened), 10, 3);

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(1, scanCount(opened));
        assertEquals(2L, tool.cachedMessageCount());
        success(tool.threadHistory(rc, "agent-a", "s-b", null, 5));
        assertEquals(2, scanCount(opened));
        assertEquals(Set.of(keyB), tool.cachedThreadKeys());
        assertEquals(2L, tool.cachedMessageCount());

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(3, scanCount(opened));
        assertEquals(Set.of(keyA), tool.cachedThreadKeys());
        assertEquals(2L, tool.cachedMessageCount());

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertEquals(3, scanCount(opened));
        assertEquals(2L, tool.cachedMessageCount());
    }

    @Test
    void oversizedThreadIsServedThenEvictedWhileOtherEntriesRemain() throws Exception {
        var base = baseStore();
        var keySmall = threadKey("s-small");
        var keyBig = threadKey("s-big");
        seed(base, keySmall, numberedMessages(1, 1, "small "));
        seed(base, keyBig, numberedMessages(1, 3, "big "));
        var opened = new ArrayList<ThreadJournal>();
        var tool = new ThreadHistoryTool(spying(base, opened), 10, 2);

        success(tool.threadHistory(rc, "agent-a", "s-small", null, 5));
        assertEquals(1, scanCount(opened));
        assertEquals(Set.of(keySmall), tool.cachedThreadKeys());

        var big = tool.threadHistory(rc, "agent-a", "s-big", null, 5);
        assertEquals(ToolResultState.SUCCESS, big.getState());
        Map<?, ?> parsed = JsonUtils.getJsonCodec().fromJson(text(big), Map.class);
        assertEquals(3, ((List<?>) parsed.get("messages")).size());
        assertEquals(3L, ((Number) parsed.get("totalMessages")).longValue());
        assertEquals(2, scanCount(opened));
        assertEquals(Set.of(keySmall), tool.cachedThreadKeys());
        assertEquals(1L, tool.cachedMessageCount());

        success(tool.threadHistory(rc, "agent-a", "s-small", null, 5));
        assertEquals(2, scanCount(opened));
        success(tool.threadHistory(rc, "agent-a", "s-big", null, 5));
        assertEquals(3, scanCount(opened));
        assertEquals(Set.of(keySmall), tool.cachedThreadKeys());
    }

    @Test
    void emptyThreadIsNotRetainedAndReportsThreadNotFoundFirst() throws Exception {
        var tool = new ThreadHistoryTool(baseStore(), 10, 1_000);
        var missing =
                tool.threadHistory(rc, "agent-a", "missing-session", null, 20, null, "some-anchor");
        assertEquals(ToolResultState.ERROR, missing.getState());
        assertTrue(text(missing).contains("Thread not found"));
        assertTrue(tool.cachedThreadKeys().isEmpty());
        assertEquals(0L, tool.cachedMessageCount());

        var missingMessage =
                tool.threadHistory(rc, "agent-a", "missing-session", null, null, "some-id");
        assertEquals(ToolResultState.ERROR, missingMessage.getState());
        assertTrue(text(missingMessage).contains("Thread not found"));
        assertTrue(tool.cachedThreadKeys().isEmpty());
    }

    @Test
    void concurrentToolCallsAcrossThreadsStayConsistent() throws Exception {
        var base = baseStore();
        int threadCount = 4;
        int messagesPerThread = 12;
        var keys = new ArrayList<ThreadKey>();
        for (int i = 0; i < threadCount; i++) {
            ThreadKey threadKey = threadKey("s-" + i);
            keys.add(threadKey);
            seed(
                    base,
                    threadKey,
                    numberedMessages(1, messagesPerThread, "needle thread " + i + " item "));
        }
        var tool = new ThreadHistoryTool(base, 2, 20);
        var start = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var workers = new ArrayList<Thread>();
        for (int w = 0; w < 4; w++) {
            final int index = w % threadCount;
            final ThreadKey threadKey = keys.get(index);
            workers.add(
                    new Thread(
                            () -> {
                                try {
                                    start.await();
                                    for (int n = 0; n < 25; n++) {
                                        var history =
                                                tool.threadHistory(
                                                        rc,
                                                        threadKey.agentId(),
                                                        threadKey.sessionId(),
                                                        threadKey.threadId(),
                                                        5);
                                        if (history.getState() != ToolResultState.SUCCESS) {
                                            throw new AssertionError(text(history));
                                        }
                                        Map<?, ?> parsed =
                                                JsonUtils.getJsonCodec()
                                                        .fromJson(text(history), Map.class);
                                        if (((Number) parsed.get("asOfSeq")).longValue()
                                                != messagesPerThread) {
                                            throw new AssertionError("bad asOfSeq");
                                        }
                                        if (((Number) parsed.get("totalMessages")).longValue()
                                                != messagesPerThread) {
                                            throw new AssertionError("bad totalMessages");
                                        }
                                        List<?> list = (List<?>) parsed.get("messages");
                                        if (list.size() != 5) {
                                            throw new AssertionError("bad window size");
                                        }
                                        Map<?, ?> last = (Map<?, ?>) list.get(4);
                                        if (!("m" + messagesPerThread).equals(last.get("id"))) {
                                            throw new AssertionError("bad tail");
                                        }
                                        var found =
                                                tool.threadHistory(
                                                        rc,
                                                        threadKey.agentId(),
                                                        threadKey.sessionId(),
                                                        threadKey.threadId(),
                                                        null,
                                                        "m" + ((n % messagesPerThread) + 1));
                                        if (found.getState() != ToolResultState.SUCCESS
                                                || !text(found)
                                                        .contains("needle thread " + index)) {
                                            throw new AssertionError(text(found));
                                        }
                                        var search =
                                                tool.threadSearch(
                                                        rc,
                                                        "needle thread " + index + " item",
                                                        threadKey.agentId(),
                                                        3);
                                        if (search.getState() != ToolResultState.SUCCESS) {
                                            throw new AssertionError(text(search));
                                        }
                                    }
                                } catch (Throwable error) {
                                    failure.compareAndSet(null, error);
                                }
                            }));
        }
        workers.forEach(Thread::start);
        start.countDown();
        for (Thread worker : workers) {
            worker.join(TimeUnit.SECONDS.toMillis(30));
            assertTrue(!worker.isAlive(), "worker finished");
        }
        assertNull(failure.get());
        assertTrue(tool.cachedThreadCount() <= 2);
        assertTrue(tool.cachedMessageCount() <= 20);
    }

    @Test
    void cacheIsScopedByStorageNamespaceForSameThreadKeyAcrossTenants() throws Exception {
        var backend = new InMemoryStore();
        var filesystem =
                new RemoteFilesystem(backend, ctx -> List.of("tenant", (String) ctx.get("tenant")));
        var store = new WorkspaceThreadJournalStore(filesystem);
        var rcA = RuntimeContext.builder().userId("u").put("tenant", "a").build();
        var rcB = RuntimeContext.builder().userId("u").put("tenant", "b").build();
        seed(store, key, rcA, numberedMessages(1, 2, "tenant-A-secret-"));
        seed(store, key, rcB, numberedMessages(1, 3, "tenant-B-message-"));
        var tool = new ThreadHistoryTool(store);

        String a = success(tool.threadHistory(rcA, "agent-a", "session-1", null, 20));
        assertTrue(a.contains("tenant-A-secret-1"));
        assertTrue(a.contains("tenant-A-secret-2"));
        assertFalse(a.contains("tenant-B-message"));

        String b = success(tool.threadHistory(rcB, "agent-a", "session-1", null, 20));
        assertTrue(b.contains("tenant-B-message-1"));
        assertTrue(b.contains("tenant-B-message-3"));
        assertFalse(b.contains("tenant-A-secret"));
        Map<?, ?> parsedB = JsonUtils.getJsonCodec().fromJson(b, Map.class);
        assertEquals(3L, ((Number) parsedB.get("totalMessages")).longValue());

        String searchB = success(tool.threadSearch(rcB, "tenant", "agent-a", 20));
        assertTrue(searchB.contains("tenant-B-message-1"));
        assertFalse(searchB.contains("tenant-A-secret"));
        String searchA = success(tool.threadSearch(rcA, "tenant", "agent-a", 20));
        assertTrue(searchA.contains("tenant-A-secret-1"));
        assertFalse(searchA.contains("tenant-B-message"));
        assertEquals(2, tool.cachedThreadCount());
    }

    @Test
    void slowJournalIoDoesNotBlockOtherCachedThreads() throws Exception {
        var base = new InMemoryThreadJournalStore();
        seed(base, threadKey("s-slow"), numberedMessages(1, 3, "slow "));
        seed(base, threadKey("s-fast"), numberedMessages(1, 3, "fast "));
        var slowEntered = new CountDownLatch(1);
        var releaseSlow = new CountDownLatch(1);
        var spyStore = spy(base);
        doAnswer(
                        invocation -> {
                            ThreadKey threadKey = invocation.getArgument(0);
                            ThreadJournal real = (ThreadJournal) invocation.callRealMethod();
                            ThreadJournal journal = spy(real);
                            if ("s-slow".equals(threadKey.sessionId())) {
                                doAnswer(
                                                scan -> {
                                                    slowEntered.countDown();
                                                    if (!releaseSlow.await(5, TimeUnit.SECONDS)) {
                                                        throw new AssertionError(
                                                                "slow scan release timed out");
                                                    }
                                                    return scan.callRealMethod();
                                                })
                                        .when(journal)
                                        .scanMetadata(anyLong(), anyLong());
                            }
                            return journal;
                        })
                .when(spyStore)
                .open(any(), any());
        var tool = new ThreadHistoryTool(spyStore);
        var slowResult = new AtomicReference<String>();
        var slowError = new AtomicReference<Throwable>();
        var slowThread =
                new Thread(
                        () -> {
                            try {
                                slowResult.set(
                                        success(
                                                tool.threadHistory(
                                                        rc, "agent-a", "s-slow", null, 5)));
                            } catch (Throwable error) {
                                slowError.set(error);
                            }
                        });
        slowThread.start();
        assertTrue(slowEntered.await(5, TimeUnit.SECONDS));
        var fastResult = new AtomicReference<String>();
        var fastError = new AtomicReference<Throwable>();
        var fastThread =
                new Thread(
                        () -> {
                            try {
                                fastResult.set(
                                        success(
                                                tool.threadHistory(
                                                        rc, "agent-a", "s-fast", null, 5)));
                            } catch (Throwable error) {
                                fastError.set(error);
                            }
                        });
        try {
            fastThread.start();
            fastThread.join(2_000);
            assertFalse(
                    fastThread.isAlive(),
                    "unrelated cached thread query blocked by slow journal I/O");
            assertNull(fastError.get());
            assertTrue(fastResult.get().contains("fast 3"));
        } finally {
            releaseSlow.countDown();
            slowThread.join(5_000);
            fastThread.join(5_000);
        }
        assertFalse(slowThread.isAlive(), "slow query finished");
        assertNull(slowError.get());
        assertTrue(slowResult.get().contains("slow 3"));
        assertEquals(2, tool.cachedThreadCount());
    }

    @Test
    void failedColdQueriesDoNotLeakCacheEntries() {
        var store = mock(ThreadJournalStore.class);
        when(store.cacheScope(any())).thenReturn("scope");
        var failingLog = mock(ThreadJournal.class);
        when(failingLog.head()).thenThrow(new JournalException("corrupt head"));
        when(store.open(any(), any())).thenReturn(failingLog);
        var tool = new ThreadHistoryTool(store, 2, 1_000);
        for (int i = 0; i < 10; i++) {
            int index = i;
            assertThrows(
                    JournalException.class,
                    () -> tool.threadHistory(rc, "agent-a", "bad-" + index, null, 5));
            assertThrows(
                    JournalException.class,
                    () -> tool.threadHistory(rc, "agent-a", "bad-msg-" + index, null, null, "m1"));
        }
        assertEquals(0, tool.cachedThreadCount());
        assertEquals(0L, tool.cachedMessageCount());
    }

    @Test
    void transientFailurePreservesWarmedCacheEntry() throws Exception {
        var base = new InMemoryThreadJournalStore();
        seed(base, key, numberedMessages(1, 2, "warm "));
        var failScan = new AtomicBoolean(false);
        var spyStore = spy(base);
        doAnswer(
                        invocation -> {
                            ThreadJournal real = (ThreadJournal) invocation.callRealMethod();
                            ThreadJournal journal = spy(real);
                            doAnswer(
                                            scan -> {
                                                if (failScan.get()) {
                                                    throw new JournalException("injected failure");
                                                }
                                                return scan.callRealMethod();
                                            })
                                    .when(journal)
                                    .scanMetadata(anyLong(), anyLong());
                            return journal;
                        })
                .when(spyStore)
                .open(any(), any());
        var tool = new ThreadHistoryTool(spyStore);
        String warm = success(tool.threadHistory(rc, "agent-a", "session-1", null, 5));
        assertTrue(warm.contains("warm 2"));
        assertEquals(1, tool.cachedThreadCount());
        assertEquals(2L, tool.cachedMessageCount());

        append(base, key, numberedMessages(3, 1, "warm "));
        failScan.set(true);
        assertThrows(
                JournalException.class,
                () -> tool.threadHistory(rc, "agent-a", "session-1", null, 5));
        assertEquals(1, tool.cachedThreadCount());
        assertEquals(2L, tool.cachedMessageCount());

        failScan.set(false);
        String recovered = success(tool.threadHistory(rc, "agent-a", "session-1", null, 5));
        assertTrue(recovered.contains("warm 3"));
        assertEquals(1, tool.cachedThreadCount());
        assertEquals(3L, tool.cachedMessageCount());
    }

    @Test
    void cachedThreadGrowingBeyondMessageCeilingIsServedThenSelfEvicted() throws Exception {
        var base = baseStore();
        var keyA = threadKey("s-a");
        seed(base, keyA, numberedMessages(1, 2, "item "));
        var opened = new ArrayList<ThreadJournal>();
        var tool = new ThreadHistoryTool(spying(base, opened), 10, 4);
        String initial = success(tool.threadHistory(rc, "agent-a", "s-a", null, 5));
        assertTrue(initial.contains("item 2"));
        assertEquals(1, tool.cachedThreadCount());
        assertEquals(2L, tool.cachedMessageCount());
        assertEquals(1, scanCount(opened));

        append(base, keyA, numberedMessages(3, 3, "item "));
        String grown = success(tool.threadHistory(rc, "agent-a", "s-a", null, 10));
        assertTrue(grown.contains("item 5"));
        assertEquals(2, scanCount(opened));
        assertEquals(0, tool.cachedThreadCount());
        assertEquals(0L, tool.cachedMessageCount());

        success(tool.threadHistory(rc, "agent-a", "s-a", null, 10));
        assertEquals(3, scanCount(opened));
        assertEquals(0, tool.cachedThreadCount());
    }

    @Test
    void customStoreWithoutCacheScopeBypassesCache() {
        var base = new InMemoryThreadJournalStore();
        seed(base, key, numberedMessages(1, 2, "plain "));
        ThreadJournalStore unscoped = base::open;
        var tool = new ThreadHistoryTool(unscoped);
        String first = success(tool.threadHistory(rc, "agent-a", "session-1", null, 5));
        String second = success(tool.threadHistory(rc, "agent-a", "session-1", null, 5));
        assertEquals(first, second);
        assertTrue(first.contains("plain 2"));
        assertEquals(0, tool.cachedThreadCount());
        assertEquals(0L, tool.cachedMessageCount());
    }
}
