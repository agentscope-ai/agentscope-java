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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceNamespaceSnapshotTest {
    private static final List<String> WORKSPACE = List.of("workspace");
    private static final String BODY = "x".repeat(17 * 1024);

    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(ints = {0, 64})
    void promptBodyReadsAreIndependentOfOrdinaryFiles(int ordinaryFiles) {
        var records = JdbcRecordStore.sqlite(directory.resolve("test.db"));
        var objects = mock(ObjectStore.class, delegatesTo(new RecordObjectStore(records)));
        try (var backend =
                new TransactionalSessionBackend(records, objects).withWakeups(Wakeups.local())) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            var files = new RemoteFilesystem(store, WORKSPACE);
            var rc = RuntimeContext.empty();
            assertTrue(files.write(rc, "/AGENTS.md", BODY).isSuccess());
            for (int i = 0; i < ordinaryFiles; i++) {
                store.put(
                        List.of("managed-workspace-files"),
                        "file-" + i,
                        Map.of("content", BODY + i));
            }

            clearInvocations(objects);
            files.readSnapshot(
                    () -> {
                        assertEquals(BODY, files.read(rc, "/AGENTS.md", 0, 1).fileData().content());
                        return files.read(rc, "/AGENTS.md", 0, 1);
                    });
            verify(objects, times(1)).read(any());

            clearInvocations(objects);
            assertEquals(ordinaryFiles + 1, context.resourceSnapshot(null).values().size());
            verify(objects, times(ordinaryFiles + 1)).read(any());

            // The first read still uses the entry version if another writer advances the thread.
            var writer = new DurableWorkspaceStore(context);
            clearInvocations(objects);
            files.readSnapshot(
                    () -> {
                        writer.delete(WORKSPACE, "/AGENTS.md");
                        assertEquals(BODY, files.read(rc, "/AGENTS.md", 0, 1).fileData().content());
                        return null;
                    });
            verify(objects, times(1)).read(any());
        }
    }

    @Test
    void zeroLimitSearchDoesNotReadObjectsInPinnedViews() {
        var records = JdbcRecordStore.sqlite(directory.resolve("zero-limit.db"));
        var objects = mock(ObjectStore.class, delegatesTo(new RecordObjectStore(records)));
        try (var backend = new TransactionalSessionBackend(records, objects)) {
            var store = new DurableWorkspaceStore(start(backend));
            store.put(WORKSPACE, "large", Map.of("content", BODY));
            doThrow(new DurableException(DurableException.Code.UNAVAILABLE, "object offline"))
                    .when(objects)
                    .read(any());

            Supplier<Boolean> emptyPage = () -> store.search(WORKSPACE, 0, 1_000_000).isEmpty();
            assertAll(
                    () -> assertTrue(store.readSnapshotByNamespace(emptyPage)),
                    () -> assertTrue(store.readSnapshot(emptyPage)),
                    () -> {
                        store.beginFinalization(null);
                        try {
                            assertTrue(emptyPage.get());
                        } finally {
                            store.endFinalization();
                        }
                    });
            verify(objects, never()).read(any());
        }
    }

    @Test
    void finalizationReadsAndReplaysOnlyTheNamespacesItsHooksUse() {
        var records = JdbcRecordStore.sqlite(directory.resolve("finalize.db"));
        var objects = mock(ObjectStore.class, delegatesTo(new RecordObjectStore(records)));
        try (var backend = new TransactionalSessionBackend(records, objects)) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            store.put(List.of("uploads"), "large", Map.of("content", BODY));
            store.put(WORKSPACE, "note", Map.of("text", "before"));
            var base = context.resourceSnapshot(null, WORKSPACE).version();
            var files = new RemoteFilesystem(store, WORKSPACE);
            doThrow(new DurableException(DurableException.Code.UNAVAILABLE, "object offline"))
                    .when(objects)
                    .read(any());

            for (int attempt = 0; attempt < 2; attempt++) {
                store.beginFinalization(base);
                var before = files.readSnapshot(() -> store.get(WORKSPACE, "note"));
                assertEquals("before", before.value().get("text"));
                long version =
                        store.putIfVersion(
                                "finish",
                                WORKSPACE,
                                "note",
                                Map.of("text", "after"),
                                before.version());
                assertTrue(version > before.version());
                assertEquals(
                        version, files.readSnapshot(() -> store.get(WORKSPACE, "note")).version());
                store.endFinalization();
            }
            assertEquals(
                    base.position() + 1,
                    context.resourceSnapshot(null, WORKSPACE).version().position());
        }
    }

    @Test
    void finalizationReturnsAndSharesCasReceiptsWithObjectStorageOffline() throws Exception {
        var records = JdbcRecordStore.sqlite(directory.resolve("offline-cas.db"));
        var objects = mock(ObjectStore.class, delegatesTo(new RecordObjectStore(records)));
        try (var backend = new TransactionalSessionBackend(records, objects)) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            var writer = new DurableWorkspaceStore(context);
            store.put(WORKSPACE, "large", Map.of("content", BODY));
            var base = store.beginFinalization(null);
            doThrow(new DurableException(DurableException.Code.UNAVAILABLE, "object offline"))
                    .when(objects)
                    .read(any());

            var ack = Map.<String, Object>of("text", "ack");
            long version = store.putIfVersion("finish", WORKSPACE, "note", ack, 0);
            assertEquals(base.position() + 1, version);
            writer.put(WORKSPACE, "note", Map.of("text", "later"));
            var pinned =
                    CompletableFuture.supplyAsync(() -> store.get(WORKSPACE, "note"))
                            .get(10, TimeUnit.SECONDS);
            assertEquals(ack, pinned.value());
            assertEquals(version, pinned.version());
            store.endFinalization();

            store.beginFinalization(base);
            assertEquals(version, store.putIfVersion("finish", WORKSPACE, "note", ack, 0));
            assertEquals(List.of(pinned), store.getMany(WORKSPACE, List.of("note")));
            verify(objects, never()).read(any());
            assertEquals(
                    DurableException.Code.UNAVAILABLE,
                    assertThrows(DurableException.class, () -> store.get(WORKSPACE, "large"))
                            .code());
            store.endFinalization();
            assertEquals(version + 1, store.get(WORKSPACE, "note").version());
        }
    }

    @Test
    void namespaceLoadMergesEarlierWritesAndDeletionsWithThePinnedBase() {
        var records = JdbcRecordStore.sqlite(directory.resolve("merge.db"));
        var objects = mock(ObjectStore.class, delegatesTo(new RecordObjectStore(records)));
        try (var backend = new TransactionalSessionBackend(records, objects)) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            var writer = new DurableWorkspaceStore(context);
            var original = Map.<String, Object>of("text", "before");
            var updated = Map.<String, Object>of("text", "after");
            store.put(WORKSPACE, "large", Map.of("content", BODY));
            for (String key : List.of("edited", "deleted", "history")) {
                store.put(WORKSPACE, key, original);
            }

            store.readSnapshotByNamespace(
                    () -> {
                        writer.put(WORKSPACE, "history", updated);
                        store.put(WORKSPACE, "edited", updated);
                        store.delete(WORKSPACE, "deleted");
                        assertNull(store.get(WORKSPACE, "deleted"));
                        verify(objects, never()).read(any());

                        assertEquals(3, store.search(WORKSPACE, 10, 0).size());
                        assertEquals(original, store.get(WORKSPACE, "history").value());
                        assertEquals(updated, store.get(WORKSPACE, "edited").value());
                        assertNull(store.get(WORKSPACE, "deleted"));
                        return null;
                    });
            verify(objects).read(any());
            assertEquals(updated, writer.get(WORKSPACE, "history").value());
        }
    }

    @Test
    void recoveredSnapshotKeepsItsNamespacePagesAndBranchAfterLeaseReplacement() {
        var pages = new AtomicInteger();
        var records =
                countHistoryPages(JdbcRecordStore.sqlite(directory.resolve("history.db")), pages);
        try (var backend = new TransactionalSessionBackend(records)) {
            var first = start(backend);
            var live = new DurableWorkspaceStore(first);
            var child = List.of("workspace", "child");
            for (int i = 0; i < 257; i++) live.put(WORKSPACE, "dir/" + i, Map.of("index", i));
            live.put(child, "dir/0", Map.of("index", -1));
            var pin = backend.resourceSnapshot(first.lease(), null, WORKSPACE);
            assertEquals(257, pin.values().size());
            assertTrue(
                    pin.values().stream().allMatch(value -> WORKSPACE.equals(value.namespace())));
            live.delete(WORKSPACE, "dir/0");
            live.put(WORKSPACE, "later", Map.of());
            live.put(child, "dir/0", Map.of("index", -2));

            backend.release(first.lease(), Duration.ZERO);
            var lease =
                    backend.claim(first.lease().thread(), "replacement", Duration.ofMinutes(2))
                            .orElseThrow();
            var recovered = new HarnessContext(backend, lease, new AtomicBoolean());
            var journal = new BackendThreadJournal(recovered, Map.of());
            journal.pinWorkspace(pin.version());
            var store =
                    new DurableWorkspaceStore(
                            recovered, () -> "unused", () -> null, () -> {}, journal);
            var files = new RemoteFilesystem(store, WORKSPACE);
            files.readSnapshot(
                    () -> {
                        var page = store.listKeys(WORKSPACE, "dir/", 256, 0);
                        var tail = store.listKeys(WORKSPACE, "dir/", 256, 256);
                        assertEquals(256, page.size());
                        assertEquals(1, tail.size());
                        assertTrue(new HashSet<>(page).addAll(tail));
                        assertEquals(0, store.get(WORKSPACE, "dir/0").value().get("index"));
                        assertNull(store.get(WORKSPACE, "later"));
                        return new RemoteFilesystem(store, child)
                                .readSnapshot(
                                        () -> {
                                            assertEquals(
                                                    -1,
                                                    store.get(child, "dir/0").value().get("index"));
                                            return null;
                                        });
                    });
            assertEquals(2, pages.get(), "Both namespaces share the 256-row page and its tail");
            var otherView = recovered.pinnedResourceSnapshots(pin.version());
            assertEquals(1, otherView.apply(child).values().size());
            assertEquals(257, otherView.apply(WORKSPACE).values().size());
            assertEquals(4, pages.get());
            assertNotNull(store.get(WORKSPACE, "later"));
            assertNull(store.get(WORKSPACE, "dir/0"));
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            backend.resourceSnapshot(
                                                    first.lease(), pin.version(), WORKSPACE))
                            .code());
            var foreign = new SessionResources.Version("another-branch", pin.version().position());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () -> backend.resourceSnapshot(lease, foreign, WORKSPACE))
                            .code());
        }
    }

    private static RecordStore countHistoryPages(RecordStore jdbc, AtomicInteger pages) {
        return countHistoryPages(jdbc, pages, () -> {});
    }

    private static RecordStore countHistoryPages(
            RecordStore jdbc, AtomicInteger pages, Runnable beforeFirstPage) {
        var records = mock(RecordStore.class, delegatesTo(jdbc));
        Function<RecordStore.Transaction, RecordStore.Transaction> instrument =
                tx -> {
                    var counted = mock(RecordStore.Transaction.class, delegatesTo(tx));
                    doAnswer(
                                    scan -> {
                                        if (pages.incrementAndGet() == 1) beforeFirstPage.run();
                                        return tx.parts(
                                                scan.getArgument(0),
                                                scan.getArgument(1),
                                                scan.getArgument(2));
                                    })
                            .when(counted)
                            .parts(contains("resource-history:"), nullable(String.class), anyInt());
                    doAnswer(
                                    fetch -> {
                                        List<String> keys = fetch.getArgument(0);
                                        assertTrue(
                                                keys.size() <= 256,
                                                "history prefetch exceeds the storage batch size");
                                        tx.prefetch(keys);
                                        return null;
                                    })
                            .when(counted)
                            .prefetch(anyList());
                    return counted;
                };
        doAnswer(
                        call -> {
                            Function<RecordStore.Transaction, Object> read = call.getArgument(1);
                            return jdbc.snapshot(call.getArgument(0), instrument.andThen(read));
                        })
                .when(records)
                .snapshot(anyString(), any());
        return records;
    }

    @Test
    void siblingReadFinishesWhileAnotherConnectionBuildsTheHistoryIndex() throws Exception {
        var pages = new AtomicInteger();
        var started = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var records =
                countHistoryPages(
                        JdbcRecordStore.sqlite(directory.resolve("concurrent.db")),
                        pages,
                        () -> {
                            started.complete(null);
                            resume.orTimeout(10, TimeUnit.SECONDS).join();
                        });
        try (var backend = new TransactionalSessionBackend(records)) {
            var context = start(backend);
            var writer = new DurableWorkspaceStore(context);
            writer.put(WORKSPACE, "key", Map.of("v", 1));
            var version = context.resourceSnapshot(null, List.of()).version();
            writer.delete(WORKSPACE, "key");
            var reader = context.pinnedResourceSnapshots(version);
            var first = CompletableFuture.supplyAsync(() -> reader.apply(WORKSPACE));
            try {
                started.get(10, TimeUnit.SECONDS);
                assertTrue(reader.apply(List.of("other")).values().isEmpty());
            } finally {
                resume.complete(null);
            }
            assertEquals(first.get(10, TimeUnit.SECONDS), reader.apply(WORKSPACE));
            assertEquals(2, pages.get());
        }
    }

    @Test
    void oversizedHistoryKeepsReplayingTheEntireRequestedNamespace() {
        var pages = new AtomicInteger();
        var records =
                countHistoryPages(JdbcRecordStore.sqlite(directory.resolve("sparse.db")), pages);
        try (var backend = new TransactionalSessionBackend(records)) {
            var context = start(backend);
            var writer = new DurableWorkspaceStore(context);
            writer.put(WORKSPACE, "before", Map.of("v", 1));
            writer.put(WORKSPACE, "deleted", Map.of());
            for (int i = 0; i < 64; i++) {
                writer.put(Collections.nCopies(32, "group-" + i), "unused", Map.of());
            }
            writer.delete(WORKSPACE, "deleted");
            writer.put(WORKSPACE, "before", Map.of("v", 2));
            writer.put(WORKSPACE, "after", Map.of("v", 3));
            var pin = context.resourceSnapshot(null, List.of()).version();
            writer.delete(WORKSPACE, "after");
            var expected = context.resourceSnapshot(pin, WORKSPACE);
            assertEquals(
                    List.of("before", "after"),
                    expected.values().stream().map(SessionResources.Value::key).toList());
            pages.set(0);
            var reader = context.pinnedResourceSnapshots(pin);
            assertEquals(expected, reader.apply(WORKSPACE));
            assertTrue(reader.apply(List.of("absent")).values().isEmpty());
            assertEquals(expected, reader.apply(WORKSPACE));
            assertEquals(3, pages.get(), "oversized views keep using namespace-scoped replay");
        }
    }

    @Test
    void concurrentPinnedReadsHydrateOnlySelectedBodiesAndRecheckOwnership() throws Exception {
        var pages = new AtomicInteger();
        var records =
                countHistoryPages(JdbcRecordStore.sqlite(directory.resolve("shared.db")), pages);
        var storage = new RecordObjectStore(records);
        var objects = mock(ObjectStore.class, delegatesTo(storage));
        try (var backend = new TransactionalSessionBackend(records, objects)) {
            var context = start(backend);
            var writer = new DurableWorkspaceStore(context);
            var child = List.of("workspace", "child");
            writer.put(WORKSPACE, "key", Map.of("content", BODY));
            writer.put(child, "key", Map.of("content", "older"));
            writer.put(child, "next", Map.of("content", "next"));
            writer.delete(child, "key");
            writer.put(child, "key", Map.of("content", BODY + " child"));
            writer.put(child, "next", Map.of("content", "updated"));
            writer.put(List.of("unused"), "file", Map.of("content", BODY + " unused"));
            var version = context.resourceSnapshot(null, List.of()).version();
            var reader = context.pinnedResourceSnapshots(version);
            assertTrue(reader.apply(List.of()).values().isEmpty());
            assertEquals(0, pages.get());
            writer.delete(child, "key");

            assertTrue(reader.apply(List.of()).values().isEmpty());
            assertEquals(1, pages.get());

            // The two namespace bodies must be readable concurrently outside the history scan.
            var reading = new CountDownLatch(2);
            doAnswer(
                            call -> {
                                reading.countDown();
                                assertTrue(reading.await(10, TimeUnit.SECONDS));
                                return storage.read(call.getArgument(0));
                            })
                    .when(objects)
                    .read(any());
            var root = CompletableFuture.supplyAsync(() -> reader.apply(WORKSPACE));
            var selected = reader.apply(child);
            assertEquals(
                    BODY,
                    root.get(10, TimeUnit.SECONDS).values().get(0).value().get("content").asText());
            assertEquals(
                    List.of("next", "key"),
                    selected.values().stream().map(SessionResources.Value::key).toList());
            assertEquals("updated", selected.values().get(0).value().get("content").asText());
            assertEquals(BODY + " child", selected.values().get(1).value().get("content").asText());
            assertEquals(1, pages.get());
            verify(objects, times(2)).read(any());

            var stopped = new HarnessContext(backend, context.lease(), new AtomicBoolean());
            var stoppedReader = stopped.pinnedResourceSnapshots(version);
            assertTrue(stoppedReader.apply(List.of()).values().isEmpty());
            stopped.stop();
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(DurableException.class, () -> stoppedReader.apply(child)).code());
            backend.release(context.lease(), Duration.ZERO);
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(DurableException.class, () -> reader.apply(child)).code());
            verify(objects, times(2)).read(any());
        }
    }

    private static HarnessContext start(SessionBackend backend) {
        var thread = new ThreadKey(new SessionKey("user", "session"), "main");
        backend.create(
                new SessionSpec(
                        thread.session(),
                        new ThreadBinding("test", "v1", "1"),
                        DurableJson.value(null)));
        backend.submit(thread, "input", DurableJson.value("hello"));
        var lease = backend.claim(thread, "owner", Duration.ofMinutes(2)).orElseThrow();
        return new HarnessContext(backend, lease, new AtomicBoolean());
    }
}
