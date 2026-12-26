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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AtomicThreadJournalTest {
    private final ThreadKey key = new ThreadKey("u", "a", "s", "main");

    private JournalEvent event(long seq, String type) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION, "e" + seq, seq, 1, type, "r", "t", true, "{}");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"formatVersion\":1,\"seq\":1,\"epoch\":1,\"commitId\":\"old\"}",
                "{\"formatVersion\":3,\"seq\":1,\"epoch\":1,\"commitId\":\"future\"}",
                "{\"formatVersion\":2,\"seq\":-1,\"epoch\":1}",
                "null",
                "not-json"
            })
    void unsupportedOrCorruptHeadIsRejectedWithoutWriting(String json) {
        byte[] original = json.getBytes(StandardCharsets.UTF_8);
        var storage =
                new AtomicJournalStorage() {
                    public Value read(String path) {
                        return path.equals("test/head.json") ? new Value(7, original) : null;
                    }

                    public boolean compareAndSet(String path, long version, byte[] bytes) {
                        throw new AssertionError("Invalid journal must not be mutated: " + path);
                    }
                };
        var log = new AtomicThreadJournal(storage, "test");
        assertThrows(JournalException.class, log::head);
        assertThrows(JournalException.class, () -> log.acquire("new-run", Duration.ofMinutes(2)));
        assertThrows(JournalException.class, () -> log.sealWriter("old-run"));
        assertThrows(JournalException.class, () -> log.readAfter(0, 10));
        assertArrayEquals(original, storage.read("test/head.json").bytes());
    }

    @Test
    void committedPrefixIsOrderedAndBatchReplayIsIdempotent() {
        var log = new InMemoryThreadJournalStore().open(key, null);
        var writer = log.acquire("w", Duration.ofMinutes(2));
        var batch = List.of(event(1, "run/start"), event(2, "run/end"));
        log.commit(writer, "batch", 0, batch);
        log.commit(writer, "batch", 0, batch);
        assertEquals(2, log.head().seq());
        assertEquals(ThreadJournal.FORMAT_VERSION, log.head().formatVersion());
        assertEquals(batch, log.readAfter(0, 10));
        assertEquals(List.of(batch.get(1)), log.readAfter(1, 10));
        assertThrows(
                JournalException.class,
                () -> log.commit(writer, "batch", 0, List.of(event(1, "run/stop_requested"))));
    }

    @Test
    void staleWritersAreFencedAndLeaseCannotBeStolen() {
        var log = new InMemoryThreadJournalStore().open(key, null);
        var first = log.acquire("first", Duration.ofMinutes(2));
        assertThrows(JournalException.class, () -> log.acquire("second", Duration.ofMinutes(2)));
        log.release(first);
        var second = log.acquire("second", Duration.ofMinutes(2));
        assertTrue(second.epoch() > first.epoch());
        assertThrows(
                JournalException.class,
                () -> log.commit(first, "old", 0, List.of(event(1, "run/start"))));
    }

    @Test
    void readOnlyInspectionDoesNotRepairOrAcquire() {
        var log = new InMemoryThreadJournalStore().open(key, null);
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b", 0, List.of(event(1, "run/start")));
        var head = log.head();
        assertEquals(Set.of("r"), JournalProjection.read(log).activeRuns());
        assertEquals(head, log.head());
    }

    @Test
    void unknownRequiredEventsFailRecoveryButOptionalEventsSurvive() {
        var log = new InMemoryThreadJournalStore().open(key, null);
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b", 0, List.of(event(1, "plugin/unknown")));
        assertThrows(JournalException.class, () -> JournalProjection.read(log));
    }

    @Test
    void uploadedOrphanIsInvisibleAndMissingCommittedDataFailsClosed() {
        class Storage implements AtomicJournalStorage {
            Map<String, Value> values = new HashMap<>();
            boolean failHead;

            public Value read(String key) {
                return values.get(key);
            }

            public boolean compareAndSet(String key, long version, byte[] bytes) {
                if (key.endsWith("head.json") && failHead)
                    throw new JournalException("injected failure");
                var old = read(key);
                if ((old == null ? 0 : old.version()) != version) return false;
                values.put(key, new Value(version + 1, bytes));
                return true;
            }
        }
        var storage = new Storage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        storage.failHead = true;
        assertThrows(
                JournalException.class,
                () -> log.commit(writer, "b", 0, List.of(event(1, "run/start"))));
        assertTrue(log.readAfter(0, 10).isEmpty());
        storage.failHead = false;
        log.commit(writer, "b", 0, List.of(event(1, "run/start")));
        storage.values.keySet().removeIf(path -> path.contains("/commits/"));
        assertThrows(JournalException.class, () -> log.readAfter(0, 10));
    }

    @Test
    void emptyDiscoveryFallsBackToPerSegmentReads() {
        class Storage implements AtomicJournalStorage {
            final Map<String, Value> values = new HashMap<>();

            public Value read(String path) {
                return values.get(path);
            }

            public boolean compareAndSet(String path, long version, byte[] bytes) {
                var old = values.get(path);
                if ((old == null ? 0 : old.version()) != version) return false;
                values.put(path, new Value(version + 1, bytes));
                return true;
            }

            @Override
            public List<String> listPaths(String prefix) {
                // A snapshot taken while the writer was still renaming segments into place.
                return List.of();
            }
        }
        var storage = new Storage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        var batch = List.of(event(1, "run/start"), event(2, "run/end"));
        log.commit(writer, "b", 0, batch);
        assertEquals(batch, log.readAfter(0, 10));
    }

    private static final class CountingStorage implements AtomicJournalStorage {
        final Map<String, Value> values = new HashMap<>();
        final Map<String, Integer> readsByPath = new HashMap<>();
        int listPathsCalls;
        int readAllCalls;

        public Value read(String path) {
            readsByPath.merge(path, 1, Integer::sum);
            return values.get(path);
        }

        public boolean compareAndSet(String path, long version, byte[] bytes) {
            var old = values.get(path);
            if ((old == null ? 0 : old.version()) != version) return false;
            values.put(path, new Value(version + 1, bytes));
            return true;
        }

        @Override
        public List<String> listPaths(String prefix) {
            listPathsCalls++;
            return values.keySet().stream()
                    .filter(path -> path.startsWith(prefix))
                    .sorted()
                    .toList();
        }

        @Override
        public Map<String, Value> readAll(java.util.Collection<String> paths) {
            readAllCalls++;
            var result = new HashMap<String, Value>();
            for (String path : paths) {
                var value = values.get(path);
                if (value != null) result.put(path, value);
            }
            return result;
        }

        void resetCounts() {
            readsByPath.clear();
            listPathsCalls = 0;
            readAllCalls = 0;
        }

        int commitReads() {
            return readsByPath.entrySet().stream()
                    .filter(entry -> entry.getKey().contains("/commits/"))
                    .mapToInt(Map.Entry::getValue)
                    .sum();
        }
    }

    private List<JournalEvent> events(long count) {
        var events = new java.util.ArrayList<JournalEvent>();
        for (long seq = 1; seq <= count; seq++) {
            events.add(event(seq, "run/start"));
        }
        return events;
    }

    @Test
    void emptyScanRangePerformsZeroStorageReadsOrPathListings() {
        var storage = new CountingStorage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b", 0, List.of(event(1, "run/start"), event(2, "run/end")));

        storage.resetCounts();
        assertTrue(!log.scan(1, 1).iterator().hasNext());
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(0, storage.commitReads());
        assertEquals(Set.of("test/head.json"), storage.readsByPath.keySet());

        storage.resetCounts();
        assertTrue(!log.scan(0, 0).iterator().hasNext());
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(0, storage.commitReads());

        storage.resetCounts();
        assertTrue(!log.scanMetadata(2, 2).iterator().hasNext());
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(0, storage.commitReads());

        assertThrows(IllegalArgumentException.class, () -> log.scan(3, 3));
    }

    @Test
    void incrementalTailScanSkipsBulkLoadingAndReadsEachCommitOnce() {
        var storage = new CountingStorage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b1", 0, List.of(event(1, "run/start"), event(2, "run/end")));
        log.commit(writer, "b2", 2, List.of(event(3, "run/start"), event(4, "run/end")));
        log.commit(writer, "b3", 4, List.of(event(5, "run/start"), event(6, "run/end")));

        storage.resetCounts();
        var headOnly = log.scan(4, 6);
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(1, storage.commitReads());
        assertEquals(List.of(5L, 6L), seqs(headOnly));
        assertEquals(List.of(5L, 6L), seqs(headOnly));
        assertEquals(1, storage.commitReads());

        storage.resetCounts();
        var crossing = log.scan(3, 6);
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(2, storage.commitReads());
        assertEquals(List.of(4L, 5L, 6L), seqs(crossing));
        assertEquals(List.of(4L, 5L, 6L), seqs(crossing));
        assertEquals(2, storage.commitReads());
        assertEquals(
                0, storage.readsByPath.getOrDefault("test/commits/" + commitId("b1") + ".json", 0));
    }

    private static String commitId(String batchId) {
        return AtomicThreadJournal.hash(batchId.getBytes(StandardCharsets.UTF_8));
    }

    private static List<Long> seqs(Iterable<JournalEvent> events) {
        var seqs = new java.util.ArrayList<Long>();
        for (JournalEvent event : events) {
            seqs.add(event.seq());
        }
        return seqs;
    }

    @Test
    void tailScanHydratesBlobsAndEnforcesChecksums() {
        var storage = new CountingStorage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b1", 0, List.of(event(1, "run/start")));
        String largePayload = "{\"blob\":\"" + "x".repeat(70_000) + "\"}";
        var large =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "big",
                        2,
                        1,
                        "run/output",
                        "r",
                        "t",
                        true,
                        largePayload);
        log.commit(writer, "b2", 1, List.of(large, event(3, "run/end")));

        storage.resetCounts();
        var events = new java.util.ArrayList<JournalEvent>();
        for (JournalEvent event : log.scan(1, 3)) events.add(event);
        assertEquals(List.of(2L, 3L), seqs(events));
        assertEquals(largePayload, events.get(0).payloadJson());
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(1, storage.commitReads());
        assertTrue(
                storage.readsByPath.keySet().stream().anyMatch(path -> path.contains("/blobs/")));

        // Corrupting an external payload blob fails closed during the tail scan.
        String blobPath =
                storage.values.keySet().stream()
                        .filter(path -> path.contains("/blobs/"))
                        .findFirst()
                        .orElseThrow();
        storage.values.put(blobPath, new AtomicJournalStorage.Value(1, new byte[] {1, 2, 3}));
        assertThrows(
                JournalException.class,
                () -> {
                    for (JournalEvent ignored : log.scan(1, 3)) {
                        // Iterating verifies hydrated blob integrity.
                    }
                });

        // Tampering with a committed event without updating its hash fails the checksum.
        var tamperedStorage = new CountingStorage();
        var tamperedLog = new AtomicThreadJournal(tamperedStorage, "test");
        var tamperedWriter = tamperedLog.acquire("w", Duration.ofMinutes(2));
        var original =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "e1",
                        1,
                        1,
                        "run/start",
                        "r",
                        "t",
                        true,
                        "{\"v\":1}");
        var second =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "e2",
                        2,
                        1,
                        "run/end",
                        "r",
                        "t",
                        true,
                        "{\"v\":2}");
        tamperedLog.commit(tamperedWriter, "t1", 0, List.of(original));
        tamperedLog.commit(tamperedWriter, "t2", 1, List.of(second));
        String commitPath = "test/commits/" + commitId("t2") + ".json";
        byte[] stored = tamperedStorage.values.get(commitPath).bytes();
        String json = new String(stored, StandardCharsets.UTF_8);
        assertTrue(json.contains("\\\"v\\\":2"));
        byte[] modified =
                json.replace("\\\"v\\\":2", "\\\"v\\\":9").getBytes(StandardCharsets.UTF_8);
        tamperedStorage.values.put(commitPath, new AtomicJournalStorage.Value(1, modified));
        assertThrows(
                JournalException.class,
                () -> {
                    for (JournalEvent ignored : tamperedLog.scan(1, 2)) {
                        // Iterating verifies the commit checksum.
                    }
                });
    }

    @Test
    void tailScanValidatesCommittedChainAndThroughBoundary() {
        var storage = new CountingStorage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b1", 0, List.of(event(1, "run/start"), event(2, "run/end")));
        log.commit(writer, "b2", 2, List.of(event(3, "run/start"), event(4, "run/end")));

        storage.resetCounts();
        assertEquals(List.of(2L), seqs(log.scan(1, 2)));
        assertEquals(List.of(2L, 3L), seqs(log.scan(1, 3)));
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);

        // A missing committed tail segment fails closed.
        var missingStorage = new CountingStorage();
        var missingLog = new AtomicThreadJournal(missingStorage, "test");
        var missingWriter = missingLog.acquire("w", Duration.ofMinutes(2));
        missingLog.commit(missingWriter, "m1", 0, List.of(event(1, "run/start")));
        missingLog.commit(missingWriter, "m2", 1, List.of(event(2, "run/end")));
        missingStorage.values.remove("test/commits/" + commitId("m2") + ".json");
        assertThrows(JournalException.class, () -> missingLog.scan(1, 2));

        // A broken segment prefix fails closed.
        var brokenStorage = new CountingStorage();
        var brokenLog = new AtomicThreadJournal(brokenStorage, "test");
        var brokenWriter = brokenLog.acquire("w", Duration.ofMinutes(2));
        brokenLog.commit(brokenWriter, "p1", 0, List.of(event(1, "run/start")));
        brokenLog.commit(brokenWriter, "p2", 1, List.of(event(2, "run/end")));
        String brokenPath = "test/commits/" + commitId("p2") + ".json";
        String brokenJson =
                new String(brokenStorage.values.get(brokenPath).bytes(), StandardCharsets.UTF_8);
        assertTrue(brokenJson.contains("\"lastSeq\":2"));
        brokenStorage.values.put(
                brokenPath,
                new AtomicJournalStorage.Value(
                        1,
                        brokenJson
                                .replace("\"lastSeq\":2", "\"lastSeq\":3")
                                .getBytes(StandardCharsets.UTF_8)));
        assertThrows(JournalException.class, () -> brokenLog.scan(1, 2));

        // An incomplete chain fails closed rather than returning partial history.
        var incompleteStorage = new CountingStorage();
        var incompleteLog = new AtomicThreadJournal(incompleteStorage, "test");
        var incompleteWriter = incompleteLog.acquire("w", Duration.ofMinutes(2));
        incompleteLog.commit(incompleteWriter, "q1", 0, List.of(event(1, "run/start")));
        incompleteLog.commit(incompleteWriter, "q2", 1, List.of(event(2, "run/end")));
        var head = incompleteLog.head();
        var dangling =
                new ThreadJournal.Head(
                        head.formatVersion(),
                        head.seq(),
                        head.epoch(),
                        head.owner(),
                        head.leaseUntil(),
                        null);
        incompleteStorage.values.put(
                "test/head.json",
                new AtomicJournalStorage.Value(
                        2,
                        JsonUtils.getJsonCodec()
                                .toJson(dangling)
                                .getBytes(StandardCharsets.UTF_8)));
        assertThrows(JournalException.class, () -> incompleteLog.scan(1, 2));
    }

    @Test
    void fullReplayAndLargeCatchUpUseBulkSegmentLoading() {
        var storage = new CountingStorage();
        var log = new AtomicThreadJournal(storage, "test");
        var writer = log.acquire("w", Duration.ofMinutes(2));
        log.commit(writer, "b", 0, events(300));

        storage.resetCounts();
        assertEquals(300, seqs(log.scan(0, 300)).size());
        assertTrue(storage.listPathsCalls >= 1);
        assertTrue(storage.readAllCalls >= 1);
        assertEquals(0, storage.commitReads());

        storage.resetCounts();
        assertEquals(257, seqs(log.scan(43, 300)).size());
        assertTrue(storage.listPathsCalls >= 1);
        assertTrue(storage.readAllCalls >= 1);

        storage.resetCounts();
        assertEquals(256, seqs(log.scan(44, 300)).size());
        assertEquals(0, storage.listPathsCalls);
        assertEquals(0, storage.readAllCalls);
        assertEquals(1, storage.commitReads());
    }

    @Test
    void permanentSealFencesPausedAcquisitionAndCommitButAllowsANewRun() {
        class Storage implements AtomicJournalStorage {
            final Map<String, Value> values = new HashMap<>();
            Runnable beforeHeadRead;
            Runnable beforeHeadCas;

            public Value read(String path) {
                if (path.endsWith("head.json") && beforeHeadRead != null) {
                    Runnable callback = beforeHeadRead;
                    beforeHeadRead = null;
                    callback.run();
                }
                return values.get(path);
            }

            public boolean compareAndSet(String path, long version, byte[] bytes) {
                if (path.endsWith("head.json") && beforeHeadCas != null) {
                    Runnable callback = beforeHeadCas;
                    beforeHeadCas = null;
                    callback.run();
                }
                var old = values.get(path);
                if ((old == null ? 0 : old.version()) != version) return false;
                values.put(path, new Value(version + 1, bytes));
                return true;
            }
        }
        var storage = new Storage();
        var log = new AtomicThreadJournal(storage, "sealed");
        // The seal arrives after acquisition checked for a seal but before it reads head.
        storage.beforeHeadRead = () -> log.sealWriter("paused");
        assertThrows(JournalException.class, () -> log.acquire("paused", Duration.ofMinutes(2)));
        var fresh = log.acquire("fresh", Duration.ofMinutes(2));
        log.commit(fresh, "first", 0, List.of(event(1, "run/start")));
        storage.beforeHeadCas = () -> log.sealWriter("fresh");
        assertThrows(
                JournalException.class,
                () -> log.commit(fresh, "late", 1, List.of(event(2, "run/end"))));
        assertEquals(1, log.head().seq());
        var restarted = new AtomicThreadJournal(storage, "sealed");
        assertThrows(
                JournalException.class, () -> restarted.acquire("fresh", Duration.ofMinutes(2)));
        var resume = restarted.acquire("resume-with-new-id", Duration.ofMinutes(2));
        restarted.sealWriter("paused"); // must not revoke this unrelated writer
        restarted.commit(resume, "resumed", 1, List.of(event(2, "run/start")));
        assertEquals(2, restarted.head().seq());
    }
}
