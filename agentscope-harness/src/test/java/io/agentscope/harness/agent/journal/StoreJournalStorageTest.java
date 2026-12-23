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
package io.agentscope.harness.agent.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.agentscope.core.journal.AtomicThreadJournal;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalException;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StoreJournalStorageTest {
    private static final List<String> NAMESPACE = List.of("session");
    private static final List<String> JOURNAL_NAMESPACE =
            List.of("session", "__agentscope_session_log_v1__");

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replaysCommittedSegmentsAcrossShortPagesWithOneBatchRead(boolean nativeListing) {
        var store =
                spy(
                        new InMemoryStore() {
                            @Override
                            public boolean supportsNativeKeyListing() {
                                return nativeListing;
                            }

                            @Override
                            public List<String> listKeys(
                                    List<String> namespace, String prefix, int limit, int offset) {
                                return super.listKeys(
                                        namespace, prefix, Math.min(limit, 2), offset);
                            }

                            @Override
                            public List<StoreItem> search(
                                    List<String> namespace, int limit, int offset) {
                                return super.search(namespace, Math.min(limit, 2), offset);
                            }
                        });
        var storage = new StoreJournalStorage(store, NAMESPACE);
        var journal = new AtomicThreadJournal(storage, "thread");
        var writer = journal.acquire("owner", Duration.ofMinutes(1));
        var events = new ArrayList<JournalEvent>();
        for (int seq = 1; seq <= 3; seq++) {
            var event =
                    new JournalEvent(
                            JournalEvent.SCHEMA_VERSION,
                            "event-" + seq,
                            seq,
                            seq,
                            "run/step",
                            "run",
                            "turn",
                            true,
                            "{}");
            journal.commit(writer, "commit-" + seq, seq - 1, List.of(event));
            events.add(event);
        }
        journal.release(writer);
        store.put(NAMESPACE, "thread/commits/unrelated.json", Map.of());
        store.put(JOURNAL_NAMESPACE, "before-commits", Map.of());
        clearInvocations(store);

        assertEquals(events, new AtomicThreadJournal(storage, "thread").readAfter(0, 10));
        if (nativeListing) {
            for (int offset : List.of(0, 2, 3)) {
                verify(store)
                        .listKeys(
                                eq(JOURNAL_NAMESPACE), eq("thread/commits/"), anyInt(), eq(offset));
            }
            verify(store, never()).search(anyList(), anyInt(), anyInt());
        } else {
            for (int offset : List.of(0, 2, 4, 5)) {
                verify(store).search(JOURNAL_NAMESPACE, 256, offset);
            }
            verify(store, never()).listKeys(anyList(), eq("thread/commits/"), anyInt(), anyInt());
        }
        verify(store).getMany(eq(JOURNAL_NAMESPACE), anyList());
    }

    @Test
    void fallbackListingStreams256RowPagesAndSortsOnlyMatchingPaths() {
        var store = mock(BaseStore.class, CALLS_REAL_METHODS);
        doReturn(true).when(store).supportsAtomicJournalStorage();
        var rows =
                IntStream.range(0, 620)
                        .mapToObj(
                                i ->
                                        new StoreItem(
                                                (i % 2 == 0 ? "commits/" : "Commits/") + (620 - i),
                                                Map.of(),
                                                1))
                        .toList();
        var offsets = new ArrayList<Integer>();
        doAnswer(
                        call -> {
                            int limit = call.getArgument(1);
                            int offset = call.getArgument(2);
                            assertEquals(256, limit);
                            offsets.add(offset);
                            return rows.stream().skip(offset).limit(limit).toList();
                        })
                .when(store)
                .search(eq(JOURNAL_NAMESPACE), anyInt(), anyInt());

        assertEquals(
                rows.stream()
                        .map(StoreItem::key)
                        .filter(key -> key.startsWith("commits/"))
                        .sorted()
                        .toList(),
                new StoreJournalStorage(store, NAMESPACE).listPaths("commits/"));
        assertEquals(List.of(0, 256, 512, 620), offsets);
        verify(store, never()).listKeys(anyList(), eq("commits/"), anyInt(), anyInt());
    }

    @Test
    void batchReadFallsBackToPointGetsForStoresWithDefaultGetMany() {
        var store = mock(BaseStore.class, CALLS_REAL_METHODS);
        doReturn(true).when(store).supportsAtomicJournalStorage();
        var row = new StoreItem("present", Map.of("bytes", "AQ=="), 7);
        doReturn(row).when(store).get(JOURNAL_NAMESPACE, "present");

        var values =
                new StoreJournalStorage(store, NAMESPACE).readAll(List.of("missing", "present"));

        assertEquals(Set.of("present"), values.keySet());
        assertEquals(7, values.get("present").version());
        assertArrayEquals(new byte[] {1}, values.get("present").bytes());
        verify(store).get(JOURNAL_NAMESPACE, "missing");
        verify(store).get(JOURNAL_NAMESPACE, "present");
    }

    @Test
    void batchReadSkipsMissingPathsAndPreservesVersionsAndBytes() {
        var storage = new StoreJournalStorage(new InMemoryStore(), NAMESPACE);
        assertTrue(storage.compareAndSet("a", 0, new byte[] {1}));
        long originalVersion = storage.read("a").version();
        assertTrue(storage.compareAndSet("a", originalVersion, new byte[] {2}));
        assertTrue(storage.compareAndSet("b", 0, new byte[] {3}));

        var values = storage.readAll(List.of("b", "missing", "a", "a"));
        assertEquals(Set.of("a", "b"), values.keySet());
        assertEquals(originalVersion + 1, values.get("a").version());
        assertEquals(storage.read("b").version(), values.get("b").version());
        assertArrayEquals(new byte[] {2}, values.get("a").bytes());
        assertArrayEquals(new byte[] {3}, values.get("b").bytes());
        assertTrue(storage.readAll(List.of()).isEmpty());
    }

    @Test
    void boundedKeysPreserveRawRowsAndBatchOnlyTheRequestedCommitLeaves() {
        class BoundedStore extends InMemoryStore implements StoreJournalStorage.BoundedKeys {
            public boolean hasJournalKey(List<String> namespace, String key) {
                return get(namespace, key) != null;
            }

            public boolean fitsFlatJournalKey(String key) {
                return key.length() <= 255;
            }
        }
        var store = spy(new BoundedStore());
        String boundary = "a".repeat(254) + Character.toString(0x1F642);
        store.put(JOURNAL_NAMESPACE, boundary, Map.of("bytes", "AQ=="));
        String prefix = boundary + "/commits/";
        String first = prefix + "a".repeat(64);
        String second = prefix + "b".repeat(64);
        var storage = new StoreJournalStorage(store, NAMESPACE);
        assertTrue(storage.compareAndSet(first, 0, new byte[] {2}));
        assertTrue(storage.compareAndSet(second, 0, new byte[] {3}));
        assertTrue(storage.compareAndSet(boundary + "/blobs/other", 0, new byte[65537]));

        var rebuilt = new StoreJournalStorage(store, NAMESPACE);
        assertTrue(rebuilt.compareAndSet(boundary, 1, new byte[] {4}));
        assertEquals(2, store.get(JOURNAL_NAMESPACE, boundary).version());
        assertTrue(rebuilt.compareAndSet(first, 1, new byte[] {5}));
        assertFalse(rebuilt.compareAndSet(first, 1, new byte[] {6}));
        assertArrayEquals(new byte[] {5}, rebuilt.read(first).bytes());
        assertEquals(4, rebuilt.listPaths(boundary).size());
        clearInvocations(store);
        assertEquals(List.of(first, second), rebuilt.listPaths(prefix));
        verify(store, never()).search(anyList(), anyInt(), anyInt());
        verify(store, never()).getMany(anyList(), anyList());
        clearInvocations(store);
        var values = rebuilt.readAll(List.of(first, second));
        assertEquals(Set.of(first, second), values.keySet());
        assertEquals(2, values.get(first).version());
        assertArrayEquals(new byte[] {5}, values.get(first).bytes());
        verify(store).getMany(JOURNAL_NAMESPACE, List.of(first, second));
        verify(store, times(2)).getMany(anyList(), anyList());
        verify(store, never()).search(anyList(), anyInt(), anyInt());
        verify(store, never())
                .listKeys(anyList(), org.mockito.ArgumentMatchers.anyString(), anyInt(), anyInt());
    }

    @Test
    void unboundedStoreKeepsExistingLongKeysAndVersions() {
        var store = new InMemoryStore();
        String path = "agents/" + "x".repeat(300) + "/head.json";
        store.put(JOURNAL_NAMESPACE, path, Map.of("bytes", "AQ=="));
        var storage = new StoreJournalStorage(store, NAMESPACE);
        assertEquals(List.of(path), storage.listPaths("agents/"));
        assertArrayEquals(new byte[] {1}, storage.readAll(List.of(path)).get(path).bytes());
        assertTrue(storage.compareAndSet(path, 1, new byte[] {2}));
        assertFalse(storage.compareAndSet(path, 0, new byte[] {3}));
        assertEquals(2, store.get(JOURNAL_NAMESPACE, path).version());
        assertArrayEquals(new byte[] {2}, storage.read(path).bytes());
    }

    @Test
    void boundsBatchRequestsForLongJournals() {
        var store = spy(new InMemoryStore());
        var storage = new StoreJournalStorage(store, NAMESPACE);
        var paths = new ArrayList<String>();
        IntStream.range(0, KeyBatches.MAX_KEYS_PER_STATEMENT)
                .mapToObj(index -> "missing/" + index)
                .forEach(paths::add);
        paths.add("present");
        assertTrue(storage.compareAndSet("present", 0, new byte[] {1}));

        assertArrayEquals(new byte[] {1}, storage.readAll(paths).get("present").bytes());
        verify(store).getMany(JOURNAL_NAMESPACE, paths.subList(0, paths.size() - 1));
        verify(store).getMany(JOURNAL_NAMESPACE, List.of("present"));
    }

    @Test
    void batchReadRejectsMalformedAndUnversionedObjectsLikePointRead() {
        var store = spy(new InMemoryStore());
        var storage = new StoreJournalStorage(store, NAMESPACE);
        store.put(JOURNAL_NAMESPACE, "malformed", Map.of("bytes", 42));
        var unversioned = new StoreItem("unversioned", Map.of("bytes", "AA=="));
        doReturn(unversioned).when(store).get(JOURNAL_NAMESPACE, "unversioned");
        doReturn(List.of(unversioned))
                .when(store)
                .getMany(JOURNAL_NAMESPACE, List.of("unversioned"));

        for (String path : List.of("malformed", "unversioned")) {
            var point = assertThrows(JournalException.class, () -> storage.read(path));
            var batch = assertThrows(JournalException.class, () -> storage.readAll(List.of(path)));
            assertEquals(point.getMessage(), batch.getMessage());
        }
    }
}
