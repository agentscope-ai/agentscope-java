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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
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
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DurableWorkspaceStoreTest {
    private static final List<String> NAMESPACE = List.of("workspace");
    private static final ThreadKey THREAD =
            new ThreadKey(new SessionKey("user", "session"), "main");
    private static final String FINALIZATION_TIME = "2026-01-01T00:00:00Z";

    @TempDir Path directory;

    @Test
    void retryOfConditionalWriteReturnsItsReceiptWithoutReplacingANewerFile() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            Map<String, Object> first = Map.of("content", "one");
            Map<String, Object> second = Map.of("content", "two");
            long created = store.putIfVersion("create", NAMESPACE, "note", first, 0);
            assertTrue(created > 0);
            assertEquals(0L, store.putIfVersion("stale", NAMESPACE, "note", first, 0));
            long updated = store.putIfVersion("edit", NAMESPACE, "note", second, created);
            assertTrue(updated > created);

            var recovered =
                    new DurableWorkspaceStore(
                            new HarnessContext(backend, context.lease(), new AtomicBoolean()));
            assertEquals(created, recovered.putIfVersion("create", NAMESPACE, "note", first, 0));
            assertEquals(0L, recovered.putIfVersion("stale", NAMESPACE, "note", first, 0));
            var changed =
                    assertThrows(
                            DurableException.class,
                            () -> recovered.putIfVersion("create", NAMESPACE, "note", second, 0));
            assertEquals(DurableException.Code.CONFLICT, changed.code());
            assertEquals(updated, recovered.get(NAMESPACE, "note").version());
            assertEquals(second, recovered.get(NAMESPACE, "note").value());
            recovered.delete(NAMESPACE, "note");
            assertEquals(0, recovered.putIfVersion("stale", NAMESPACE, "note", first, 0));
            recovered.readSnapshot(
                    () -> {
                        assertEquals(
                                created,
                                recovered.putIfVersion("create", NAMESPACE, "note", first, 0));
                        assertNull(recovered.get(NAMESPACE, "note"));
                        return null;
                    });
            assertNull(recovered.get(NAMESPACE, "note"));
            assertTrue(recovered.putIfVersion("new", NAMESPACE, "note", first, 0) > updated);
        }
    }

    @Test
    void olderReceiptsCannotUndoLaterMutationsInTheSameSnapshot() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var store = new DurableWorkspaceStore(start(backend));
            Map<String, Object> first = Map.of("content", "one");
            Map<String, Object> second = Map.of("content", "two");
            store.readSnapshot(
                    () -> {
                        var create = store.putIfVersion("create", NAMESPACE, "note", first, 0);
                        var edit = store.putIfVersion("edit", NAMESPACE, "note", second, create);
                        assertEquals(
                                create, store.putIfVersion("create", NAMESPACE, "note", first, 0));
                        assertEquals(second, store.get(NAMESPACE, "note").value());
                        store.delete(NAMESPACE, "note");
                        assertEquals(
                                edit,
                                store.putIfVersion("edit", NAMESPACE, "note", second, create));
                        assertNull(store.get(NAMESPACE, "note"));
                        return null;
                    });
        }
    }

    @Test
    void explicitMutationIdLimitCountsUtf16CodeUnits() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var invoked = new AtomicInteger();
            var store =
                    new DurableWorkspaceStore(
                            start(backend),
                            () -> "unused",
                            () -> null,
                            invoked::incrementAndGet,
                            null);
            var value = Map.<String, Object>of("content", "one");
            String boundary = "😀".repeat(128);
            assertTrue(store.putIfVersion(boundary, NAMESPACE, "note", value, 0) > 0);
            var tooLong =
                    assertThrows(
                            DurableException.class,
                            () -> store.putIfVersion(boundary + "a", NAMESPACE, "note", value, 0));
            assertEquals(DurableException.Code.INVALID, tooLong.code());
            assertEquals(1, invoked.get());
        }
    }

    @Test
    void readsExactKeysAndVersionsFromThePinnedInvocationSnapshot() throws Exception {
        try (var backend = spy(LocalBackend.open(directory))) {
            var context = start(backend);
            var log = new BackendThreadJournal(context, Map.of());
            var store =
                    new DurableWorkspaceStore(
                            context, () -> UUID.randomUUID().toString(), () -> null, () -> {}, log);
            store.put(NAMESPACE, "dir/b", Map.of("text", "second"));
            store.put(NAMESPACE, "dir/z", Map.of("text", "original"));
            store.put(NAMESPACE, "dir%/outside", Map.of());
            store.put(List.of("workspace", "child"), "dir/child", Map.of());
            var z = store.get(NAMESPACE, "dir/z");
            var b = store.get(NAMESPACE, "dir/b");
            var pin = backend.resourceSnapshot(context.lease(), null).version();
            log.pinWorkspace(pin);
            store.put(NAMESPACE, "dir/z", Map.of("text", "updated"));
            store.delete(NAMESPACE, "dir/b");
            store.put(NAMESPACE, "dir/c", Map.of());
            clearInvocations(backend);

            store.readSnapshot(
                    () -> {
                        assertEquals(
                                List.of("dir/z", "dir/b"),
                                store.listKeys(NAMESPACE, "dir/", 10, 0));
                        assertEquals(List.of("dir/b"), store.listKeys(NAMESPACE, "dir/", 1, 1));
                        assertEquals(List.of("dir/z"), store.listKeys(NAMESPACE, "dir/", 1, -1));
                        assertEquals(
                                List.of("dir%/outside"), store.listKeys(NAMESPACE, "dir%", 1, 0));
                        assertEquals(
                                List.of(b, z, b),
                                store.readSnapshot(
                                        () ->
                                                store.getMany(
                                                        NAMESPACE,
                                                        List.of(
                                                                "dir/b", "dir/c", "dir/z",
                                                                "dir/b"))));
                        return null;
                    });
            verify(backend).resourceSnapshot(context.lease(), pin);
            verify(backend, never()).resource(any(), any());

            assertEquals(
                    Set.of("dir/c", "dir/z"), Set.copyOf(store.listKeys(NAMESPACE, "dir/", 10, 0)));
            assertEquals(
                    List.of(store.get(NAMESPACE, "dir/z")),
                    store.getMany(NAMESPACE, List.of("dir/b", "dir/z")));
        }
    }

    @Test
    void rawSearchAndKeyListingKeepTheirOwnPaginationInEveryView() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var store = new DurableWorkspaceStore(start(backend));
            List<String> root = List.of();
            store.put(root, "a", Map.of("text", "root"));
            var row = store.get(root, "a");
            checkEveryView(
                    store,
                    () -> {
                        assertEquals(row, store.get(root, "a"));
                        assertEquals(List.of(row), store.search(root, 1000, 0));
                        // A zero limit checks the Request offset boundary without a JDBC key scan.
                        assertTrue(store.search(root, 0, 1_000_000).isEmpty());
                        assertEquals(
                                List.of("a"), store.listKeys(root, null, Integer.MAX_VALUE, -1));
                        assertTrue(store.listKeys(root, "", 1, Integer.MAX_VALUE).isEmpty());
                        assertThrows(
                                IllegalArgumentException.class, () -> store.search(root, -1, 0));
                        assertThrows(
                                IllegalArgumentException.class, () -> store.search(root, 1001, 0));
                        assertThrows(
                                IllegalArgumentException.class, () -> store.search(root, 1, -1));
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> store.search(root, 0, 1_000_001));
                        return null;
                    });
        }
    }

    @Test
    void readNamespacesMatchTheResourceRequestInEveryView() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var store = new DurableWorkspaceStore(start(backend));
            String part = "😀".repeat(128);
            var boundary = Collections.nCopies(32, part);
            store.put(boundary, "note", Map.of("text", "kept"));
            var row = store.get(boundary, "note");
            checkEveryView(
                    store,
                    () -> {
                        assertEquals(Map.of("text", "kept"), store.get(boundary, "note").value());
                        assertEquals(
                                List.of(row, row),
                                store.getMany(boundary, List.of("note", "missing", "note")));
                        assertEquals(List.of(row), store.search(boundary, 1, 0));
                        assertTrue(store.getMany(null, List.of()).isEmpty());
                        assertTrue(store.listKeys(null, "", 0, 0).isEmpty());
                        checkInvalidNamespace(store, List.of(part + "x"), DurableException.class);
                        checkInvalidNamespace(store, List.of(" "), DurableException.class);
                        checkInvalidNamespace(
                                store,
                                Collections.nCopies(33, "a"),
                                IllegalArgumentException.class);
                        checkInvalidNamespace(store, null, IllegalArgumentException.class);
                        checkInvalidNamespace(
                                store, Arrays.asList("a", null), NullPointerException.class);
                        return null;
                    });
        }
    }

    private static void checkEveryView(DurableWorkspaceStore store, Supplier<Void> read) {
        assertAll(
                () -> assertAll("live", read::get),
                () -> assertAll("full snapshot", () -> store.readSnapshot(read)),
                () -> assertAll("namespace snapshot", () -> store.readSnapshotByNamespace(read)));
    }

    private static void checkInvalidNamespace(
            DurableWorkspaceStore store,
            List<String> namespace,
            Class<? extends RuntimeException> failure) {
        assertAll(
                () -> assertThrows(failure, () -> store.get(namespace, "note")),
                () -> assertThrows(failure, () -> store.getMany(namespace, List.of("note"))),
                () -> assertThrows(failure, () -> store.search(namespace, 0, 0)),
                () -> assertThrows(failure, () -> store.listKeys(namespace, "", 1, 0)));
    }

    @Test
    void pinnedPointReadsUseTheSameKeyLimitsAsLiveReads() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var store = new DurableWorkspaceStore(start(backend));
            var boundary = "😀".repeat(128);
            store.put(NAMESPACE, boundary, Map.of("text", "kept"));
            var row = store.get(NAMESPACE, boundary);
            Runnable check =
                    () -> {
                        assertEquals(
                                List.of(row, row),
                                store.getMany(NAMESPACE, List.of(boundary, boundary)));
                        assertEquals(
                                DurableException.Code.INVALID,
                                assertThrows(
                                                DurableException.class,
                                                () -> store.get(NAMESPACE, boundary + "a"))
                                        .code());
                        assertEquals(
                                DurableException.Code.INVALID,
                                assertThrows(
                                                DurableException.class,
                                                () ->
                                                        store.getMany(
                                                                NAMESPACE, List.of(boundary, " ")))
                                        .code());
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> store.getMany(NAMESPACE, Arrays.asList(boundary, null)));
                    };
            check.run();
            store.readSnapshotByNamespace(
                    () -> {
                        check.run();
                        return null;
                    });
        }
    }

    @Test
    void pinnedPagesKeepReplayOrderAcrossMutationAndNamespaceChanges() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var store = new DurableWorkspaceStore(start(backend));
            var other = List.of("other");
            for (String key : List.of("dir/c", "z", "dir/b", "dir/a")) {
                store.put(NAMESPACE, key, Map.of("text", key));
            }
            store.put(other, "dir/other", Map.of());
            store.readSnapshot(
                    () -> {
                        var ordered =
                                List.of("dir/a", "dir/b", "dir/c").stream()
                                        .sorted(Comparator.comparing(DurableJson::hash))
                                        .toList();
                        assertEquals(
                                ordered.subList(0, 2), store.listKeys(NAMESPACE, "dir/", 2, 0));
                        assertEquals(
                                ordered.subList(2, 3), store.listKeys(NAMESPACE, "dir/", 2, 2));
                        assertTrue(
                                store.listKeys(NAMESPACE, "dir/", 1, Integer.MAX_VALUE).isEmpty());
                        assertEquals(List.of("dir/other"), store.listKeys(other, "dir/", 2, 0));
                        var replacement = Map.<String, Object>of("text", "changed");
                        var removed = ordered.get(0);
                        var kept = ordered.get(1);
                        store.search(NAMESPACE, 2, 0);
                        store.put(NAMESPACE, kept, replacement);
                        assertEquals(
                                replacement,
                                store.search(NAMESPACE, 10, 0).stream()
                                        .filter(item -> item.key().equals(kept))
                                        .findFirst()
                                        .orElseThrow()
                                        .value());
                        store.delete(NAMESPACE, removed);
                        store.put(NAMESPACE, "dir/new", Map.of());
                        var updated =
                                List.of(kept, ordered.get(2), "dir/new").stream()
                                        .sorted(Comparator.comparing(DurableJson::hash))
                                        .toList();
                        assertEquals(updated, store.listKeys(NAMESPACE, "dir/", 100, 0));
                        return null;
                    });
        }
    }

    @Test
    void liveExistenceProbeStopsAfterOneSearchPageWithoutOpeningASnapshot() throws Exception {
        try (var backend = spy(LocalBackend.open(directory))) {
            var context = start(backend);
            var store = new DurableWorkspaceStore(context);
            for (int i = 0; i < 120; i++) store.put(NAMESPACE, "dir/" + i, Map.of());
            var first = store.search(NAMESPACE, 1, 0).get(0).key();
            clearInvocations(backend);

            var probe = store.listKeys(NAMESPACE, "dir/", 1, 0);
            assertEquals(List.of(), store.listKeys(NAMESPACE, "dir/", 0, 0));
            assertEquals(List.of(), store.getMany(NAMESPACE, List.of()));
            verify(backend, never()).resourceSnapshot(any(), any());
            verify(backend).resource(eq(context.lease()), any());
            assertEquals(List.of(first), probe);
        }
    }

    @Test
    void finalizationBatchReadsReplayTheHistoricalVersionAndOverlayTheSameCasReceipt()
            throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var context = start(backend);
            var live = new DurableWorkspaceStore(context);
            live.put(NAMESPACE, "dir/a", Map.of("text", "original"));
            var original = live.get(NAMESPACE, "dir/a");
            var base = backend.resourceSnapshot(context.lease(), null).version();

            var first = finalizationStore(context);
            first.beginFinalization(base);
            var updated = finalizeWrite(first, original);
            first.endFinalization();
            live.put(NAMESPACE, "dir/b", Map.of("text", "written later"));
            var recovered =
                    finalizationStore(
                            new HarnessContext(backend, context.lease(), new AtomicBoolean()));
            recovered.beginFinalization(base);
            assertEquals(List.of("dir/a"), recovered.listKeys(NAMESPACE, "dir/", 10, 0));
            assertEquals(updated, finalizeWrite(recovered, original));
            recovered.endFinalization();
            assertEquals(
                    Set.of("dir/a", "dir/b"),
                    Set.copyOf(recovered.listKeys(NAMESPACE, "dir/", 10, 0)));
        }
    }

    @Test
    void directoryDeleteReplaysPartiallyPersistedSearchOrderedFinalization() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var context = start(backend);
            var live = new DurableWorkspaceStore(context);
            for (String key : List.of("dir", "/dir/a", "/dir/b", "dir/legacy", "/directory/c")) {
                live.put(NAMESPACE, key, Map.of());
            }
            var base = backend.resourceSnapshot(context.lease(), null).version();

            var first = orderedFinalizationStore(context, "delete");
            first.beginFinalization(base);
            var historicalKeys =
                    first.search(NAMESPACE, 10, 0).stream()
                            .map(StoreItem::key)
                            .map(key -> key.startsWith("/") ? key : "/" + key)
                            .filter(key -> key.equals("/dir") || key.startsWith("/dir/"))
                            .toList();
            assertEquals(List.of("/dir/b", "/dir/legacy", "/dir/a", "/dir"), historicalKeys);
            // Upstream used SEARCH order, including relative rows normalized to a leading slash.
            first.delete(NAMESPACE, historicalKeys.get(0));
            first.delete(NAMESPACE, historicalKeys.get(1));
            first.endFinalization();
            live.put(NAMESPACE, "/dir/new", Map.of());
            long beforeReplay =
                    backend.resourceSnapshot(context.lease(), null).version().position();

            var recovered =
                    orderedFinalizationStore(
                            new HarnessContext(backend, context.lease(), new AtomicBoolean()),
                            "delete");
            recovered.beginFinalization(base);
            var filesystem = new RemoteFilesystem(recovered, NAMESPACE);
            assertTrue(filesystem.delete(RuntimeContext.empty(), "/dir").isSuccess());
            recovered.endFinalization();

            assertEquals(
                    Set.of("/dir/new", "dir", "dir/legacy", "/directory/c"),
                    Set.copyOf(live.listKeys(NAMESPACE, "", 10, 0)));
            assertEquals(
                    beforeReplay + 2,
                    backend.resourceSnapshot(context.lease(), null).version().position());
        }
    }

    @Test
    void finalizationReplaysRawRelativePointOperationsWithoutMergingAliases() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var context = start(backend);
            var live = new DurableWorkspaceStore(context);
            var rc = RuntimeContext.empty();
            live.put(NAMESPACE, "/note.txt", fileValue("absolute note"));
            live.put(NAMESPACE, "/upload.txt", fileValue("absolute upload"));
            var base = backend.resourceSnapshot(context.lease(), null).version();

            var first = orderedFinalizationStore(context, "point");
            first.beginFinalization(base);
            // Baseline write/edit/upload receipts used the supplied key, even beside an alias.
            assertTrue(first.putIfVersion(NAMESPACE, "note.txt", fileValue("original"), 0));
            var written = first.get(NAMESPACE, "note.txt");
            assertTrue(
                    first.putIfVersion(
                            NAMESPACE, "note.txt", fileValue("edited"), written.version()));
            first.put(NAMESPACE, "upload.txt", fileValue("uploaded"));
            first.endFinalization();
            var beforeReplay = backend.resourceSnapshot(context.lease(), null).version();

            var recovered = orderedFinalizationStore(context, "point");
            recovered.beginFinalization(base);
            var filesystem = new RemoteFilesystem(recovered, NAMESPACE);
            assertFalse(filesystem.read(rc, "note.txt", 0, 0).isSuccess());
            assertFalse(filesystem.downloadFiles(rc, List.of("upload.txt")).get(0).isSuccess());
            assertTrue(filesystem.write(rc, "note.txt", "original").isSuccess());
            assertEquals("original", filesystem.read(rc, "note.txt", 0, 0).fileData().content());
            assertTrue(filesystem.edit(rc, "note.txt", "original", "edited", false).isSuccess());
            var uploaded = "uploaded".getBytes(StandardCharsets.UTF_8);
            assertTrue(
                    filesystem
                            .uploadFiles(rc, List.of(Map.entry("upload.txt", uploaded)))
                            .get(0)
                            .isSuccess());
            assertArrayEquals(
                    uploaded, filesystem.downloadFiles(rc, List.of("upload.txt")).get(0).content());
            assertEquals(
                    "absolute note", filesystem.read(rc, "/note.txt", 0, 0).fileData().content());
            assertEquals(
                    List.of("/note.txt", "/upload.txt", "note.txt", "upload.txt"),
                    filesystem.glob(rc, "*.txt", "/").matches().stream()
                            .map(FileInfo::path)
                            .toList());
            recovered.endFinalization();

            assertEquals(beforeReplay, backend.resourceSnapshot(context.lease(), null).version());
        }
    }

    @Test
    void finalizationOverlayMoveReusesTheHistoricalTemplateCopyReceipt() throws Exception {
        try (var backend = LocalBackend.open(directory.resolve("store"))) {
            var context = start(backend);
            var live = new DurableWorkspaceStore(context);
            live.put(NAMESPACE, "note.md", fileValue("relative"));
            var base = backend.resourceSnapshot(context.lease(), null).version();
            var template = Files.createDirectory(directory.resolve("template"));
            Files.writeString(template.resolve("note.md"), "template");

            var original = orderedFinalizationStore(context, "overlay");
            original.beginFinalization(base);
            assertTrue(original.putIfVersion(NAMESPACE, "/copied.md", fileValue("template"), 0));
            original.endFinalization();
            var beforeReplay = backend.resourceSnapshot(context.lease(), null).version();

            var recovered = orderedFinalizationStore(context, "overlay");
            recovered.beginFinalization(base);
            var filesystem =
                    new OverlayFilesystem(
                            new RemoteFilesystem(recovered, NAMESPACE),
                            new LocalFilesystem(template, true));
            assertTrue(
                    filesystem.move(RuntimeContext.empty(), "/note.md", "/copied.md").isSuccess());
            recovered.endFinalization();

            assertEquals(fileValue("template"), live.get(NAMESPACE, "/copied.md").value());
            assertEquals(fileValue("relative"), live.get(NAMESPACE, "note.md").value());
            assertEquals(beforeReplay, backend.resourceSnapshot(context.lease(), null).version());
        }
    }

    @Test
    void directoryMoveReplaysPartiallyPersistedInterleavedFinalization() throws Exception {
        try (var backend = LocalBackend.open(directory)) {
            var context = start(backend);
            var live = new DurableWorkspaceStore(context);
            live.put(NAMESPACE, "/dir/a", fileValue("absolute a"));
            live.put(NAMESPACE, "/dir/b", fileValue("b"));
            live.put(NAMESPACE, "dir/a", fileValue("relative a"));
            live.put(NAMESPACE, "archive/a", fileValue("previous destination"));
            var base = backend.resourceSnapshot(context.lease(), null).version();

            var first = orderedFinalizationStore(context, "move");
            first.beginFinalization(base);
            assertEquals(List.of("/dir/b", "/dir/a"), first.listKeys(NAMESPACE, "/dir/", 10, 0));
            assertEquals(
                    List.of("/dir/b", "dir/a", "/dir/a"),
                    first.search(NAMESPACE, 10, 0).stream()
                            .map(StoreItem::key)
                            .filter(key -> key.startsWith("/dir/") || key.startsWith("dir/"))
                            .toList());
            // Stop after the write from the relative row, before its paired delete.
            first.put(NAMESPACE, "/archive/b", first.get(NAMESPACE, "/dir/b").value());
            first.delete(NAMESPACE, "/dir/b");
            first.put(NAMESPACE, "/archive/a", first.get(NAMESPACE, "dir/a").value());
            first.endFinalization();
            long beforeReplay =
                    backend.resourceSnapshot(context.lease(), null).version().position();

            var recovered = orderedFinalizationStore(context, "move");
            recovered.beginFinalization(base);
            var filesystem = new RemoteFilesystem(recovered, NAMESPACE);
            assertTrue(filesystem.move(RuntimeContext.empty(), "dir", "archive").isSuccess());
            recovered.endFinalization();

            assertEquals(
                    Set.of("/archive/a", "/archive/b", "archive/a", "dir/a"),
                    Set.copyOf(live.listKeys(NAMESPACE, "", 10, 0)));
            assertEquals(fileValue("absolute a"), live.get(NAMESPACE, "/archive/a").value());
            assertEquals(fileValue("relative a"), live.get(NAMESPACE, "dir/a").value());
            assertEquals(fileValue("b"), live.get(NAMESPACE, "/archive/b").value());
            assertEquals(
                    fileValue("previous destination"), live.get(NAMESPACE, "archive/a").value());
            assertEquals(
                    beforeReplay + 3,
                    backend.resourceSnapshot(context.lease(), null).version().position());
        }
    }

    private static Map<String, Object> fileValue(String content) {
        return Map.of(
                "content",
                content,
                "encoding",
                "utf-8",
                "created_at",
                FINALIZATION_TIME,
                "modified_at",
                FINALIZATION_TIME);
    }

    private static StoreItem finalizeWrite(DurableWorkspaceStore store, StoreItem original) {
        assertEquals(List.of(original), store.getMany(NAMESPACE, List.of("dir/a", "dir/b")));
        assertTrue(
                store.putIfVersion(
                        NAMESPACE, "dir/a", Map.of("text", "updated"), original.version()));
        var updated = store.getMany(NAMESPACE, List.of("dir/a", "dir/b")).get(0);
        assertEquals(original.version() + 1, updated.version());
        assertEquals(Map.of("text", "updated"), updated.value());
        return updated;
    }

    private static DurableWorkspaceStore finalizationStore(HarnessContext context) {
        return new DurableWorkspaceStore(context, () -> "finalize-cas", () -> null, () -> {}, null);
    }

    private static DurableWorkspaceStore orderedFinalizationStore(
            HarnessContext context, String frame) {
        var slot = new AtomicInteger();
        return new DurableWorkspaceStore(
                context,
                () -> "finalization:" + frame + ":io:" + slot.getAndIncrement(),
                () -> FINALIZATION_TIME,
                () -> {},
                null);
    }

    private static HarnessContext start(SessionBackend backend) {
        backend.create(
                new SessionSpec(
                        THREAD.session(),
                        new ThreadBinding("test", "v1", "1"),
                        DurableJson.value(null)));
        backend.submit(THREAD, "input", DurableJson.value("hello"));
        var lease = backend.claim(THREAD, "owner", Duration.ofMinutes(1)).orElseThrow();
        return new HarnessContext(backend, lease, new AtomicBoolean());
    }
}
