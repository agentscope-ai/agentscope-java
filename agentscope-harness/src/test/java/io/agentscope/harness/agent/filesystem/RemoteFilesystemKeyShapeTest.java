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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Covers legacy file key identity for both verbatim and normalizing stores. */
class RemoteFilesystemKeyShapeTest {

    private static final RuntimeContext CTX = RuntimeContext.empty();
    private static final List<String> NS = List.of("shared");

    @Test
    void aStoreThatNormalizesKeysListsOnlyTheStoredPrefix() {
        BaseStore store = spy(new NormalizingStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        fs.write(CTX, "/memory/a.md", "x");

        List<FileInfo> entries = fs.ls(CTX, "/memory").entries();

        // The path is reported in the shape the store holds it.
        assertEquals(List.of("memory/a.md"), entries.stream().map(FileInfo::path).toList());
        // A second page checks for the end of the same prefix, not the other key shape.
        verify(store).listKeys(eq(NS), eq("memory/"), anyInt(), eq(0));
        verify(store).listKeys(eq(NS), eq("memory/"), anyInt(), eq(1));
        verify(store, never()).listKeys(anyList(), eq("/memory/"), anyInt(), anyInt());
        assertEquals(
                List.of("memory/a.md"),
                fs.glob(CTX, "*.md", "/").matches().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of(new GrepMatch("memory/a.md", 1, "x")),
                fs.grep(CTX, "x", "/", null).matches());
    }

    @Test
    void aStoreThatKeepsKeyShapeScansBoth() {
        BaseStore store = spy(new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        fs.write(CTX, "/memory/a.md", "x");

        assertEquals(1, fs.ls(CTX, "/memory").entries().size());
        verify(store).listKeys(eq(NS), eq("/memory/"), anyInt(), eq(0));
        verify(store).listKeys(eq(NS), eq("/memory/"), anyInt(), eq(1));
        verify(store).listKeys(eq(NS), eq("memory/"), anyInt(), eq(0));
    }

    @Test
    void defaultCompositeReadsLegacyRemoteFileInsteadOfTheLocalTemplate(@TempDir Path workspace)
            throws Exception {
        InMemoryStore store = new InMemoryStore();
        RuntimeContext rc = RuntimeContext.builder().userId("reader").sessionId("session").build();
        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .toFilesystem(workspace, "agent-a", rc1 -> List.of());
        Files.createDirectories(workspace.resolve("memory"));
        Files.writeString(workspace.resolve("memory/notes.md"), "local template");
        store.put(
                List.of("agents", "agent-a", "users", "reader", "memory"),
                "notes.md",
                Map.of("content", "remote legacy value"));

        for (String path : List.of("/memory/notes.md", "memory/notes.md")) {
            var result = fs.read(rc, path, 0, 0);
            assertTrue(result.isSuccess(), result::error);
            assertEquals("remote legacy value", result.fileData().content());
        }
    }

    @Test
    void editUpdatesTheLegacyItemVersion() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "notes.md", Map.of("content", "old"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.edit(CTX, "/notes.md", "old", "new", false).isSuccess());

        assertEquals("new", store.get(NS, "notes.md").value().get("content"));
        assertEquals(2L, store.get(NS, "notes.md").version());
        assertNull(store.get(NS, "/notes.md"));
    }

    @Test
    void downloadsResolveEitherKeyShapeAndKeepTheRequestedPaths() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "legacy.md", Map.of("content", "legacy"));
        store.put(NS, "/canonical.md", Map.of("content", "canonical"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        List<FileDownloadResponse> downloads =
                fs.downloadFiles(CTX, List.of("/legacy.md", "canonical.md"));

        assertEquals(
                List.of("/legacy.md", "canonical.md"),
                downloads.stream().map(FileDownloadResponse::path).toList());
        assertArrayEquals("legacy".getBytes(StandardCharsets.UTF_8), downloads.get(0).content());
        assertArrayEquals("canonical".getBytes(StandardCharsets.UTF_8), downloads.get(1).content());
    }

    @Test
    void writeCreatesOnlyTheCanonicalKey() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.write(CTX, "notes.md", "original").isSuccess());
        assertFalse(fs.write(CTX, "/notes.md", "duplicate").isSuccess());
        assertEquals("original", store.get(NS, "/notes.md").value().get("content"));
        assertNull(store.get(NS, "notes.md"));
    }

    @Test
    void writeDoesNotCreateOverAnExistingLegacyKey() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "notes.md", Map.of("content", "legacy"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertFalse(fs.write(CTX, "/notes.md", "duplicate").isSuccess());
        assertNull(store.get(NS, "/notes.md"));
        assertEquals("legacy", store.get(NS, "notes.md").value().get("content"));
    }

    @Test
    void uploadOverwritesTheExistingKeyInPlace() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "legacy.md", Map.of("content", "old"));
        store.put(NS, "/canonical.md", Map.of("content", "old"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        byte[] updated = "updated".getBytes(StandardCharsets.UTF_8);

        var results =
                fs.uploadFiles(
                        CTX,
                        List.of(
                                Map.entry("/legacy.md", updated),
                                Map.entry("canonical.md", updated),
                                Map.entry("new.md", updated)));

        assertTrue(results.stream().allMatch(result -> result.isSuccess()));
        assertEquals("updated", store.get(NS, "legacy.md").value().get("content"));
        assertEquals("updated", store.get(NS, "/canonical.md").value().get("content"));
        assertEquals("updated", store.get(NS, "/new.md").value().get("content"));
        assertEquals(3, store.size());
    }

    @Test
    void listingsAndReadsPreferTheCanonicalKeyWhenBothExist() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "notes.md", Map.of("content", "needle from legacy"));
        store.put(NS, "/notes.md", Map.of("content", "needle from canonical"));
        store.put(NS, "nested/notes.md", Map.of("content", "legacy child"));
        store.put(NS, "/nested/notes.md", Map.of("content", "canonical child"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertEquals("needle from canonical", fs.read(CTX, "notes.md", 0, 0).fileData().content());
        assertEquals(
                List.of("/nested/", "/notes.md"),
                fs.ls(CTX, "/").entries().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of("/nested/notes.md"),
                fs.ls(CTX, "nested").entries().stream().map(FileInfo::path).toList());
        List<GrepMatch> expected = List.of(new GrepMatch("/notes.md", 1, "needle from canonical"));
        for (String root : List.of("/", ".")) {
            assertEquals(
                    List.of("/nested/notes.md", "/notes.md"),
                    fs.glob(CTX, "*.md", root).matches().stream().map(FileInfo::path).toList());
            assertEquals(expected, fs.grep(CTX, "needle", root, null).matches());
        }
        assertEquals(expected, fs.grep(CTX, "needle", "notes.md", null).matches());
    }

    @Test
    void deleteRemovesBothAliases() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "notes.md", Map.of("content", "legacy"));
        store.put(NS, "/notes.md", Map.of("content", "canonical"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.delete(CTX, "notes.md").isSuccess());

        assertNull(store.get(NS, "/notes.md"));
        assertNull(store.get(NS, "notes.md"));
    }

    @Test
    void moveUsesTheCanonicalSourceAndUpdatesAnExistingLegacyDestination() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "src.md", Map.of("content", "legacy"));
        store.put(NS, "/src.md", Map.of("content", "canonical"));
        store.put(NS, "dst.md", Map.of("content", "old destination"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.move(CTX, "src.md", "/dst.md").isSuccess());

        assertEquals("canonical", store.get(NS, "dst.md").value().get("content"));
        assertEquals(1, store.size());
    }

    @Test
    void moveToAnotherSpellingOfTheSamePathDoesNotChangeEitherAlias() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "notes.md", Map.of("content", "legacy"));
        store.put(NS, "/notes.md", Map.of("content", "canonical"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.move(CTX, "/notes.md", "notes.md").isSuccess());

        assertEquals("legacy", store.get(NS, "notes.md").value().get("content"));
        assertEquals("canonical", store.get(NS, "/notes.md").value().get("content"));
        assertEquals(1L, store.get(NS, "/notes.md").version());
        assertFalse(fs.move(CTX, "/absent.md", "absent.md").isSuccess());
    }

    @Test
    void samePathMovesDoNotDeleteFilesInANormalizingStore() {
        InMemoryStore store = new NormalizingStore();
        store.put(NS, "memory/notes.md", Map.of("content", "original"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.move(CTX, "memory", "/memory/").isSuccess());
        assertTrue(fs.move(CTX, "memory/notes.md", "/memory/notes.md").isSuccess());

        assertEquals("original", store.get(NS, "memory/notes.md").value().get("content"));
        assertEquals(1L, store.get(NS, "memory/notes.md").version());
    }

    @Test
    void routedMoveWithExtraSlashesDoesNotRewriteOrDeleteTheSameObject(@TempDir Path workspace) {
        InMemoryStore store = new NormalizingStore();
        RemoteFilesystem remote = new RemoteFilesystem(store, NS);
        var fs =
                new CompositeFilesystem(new LocalFilesystem(workspace), Map.of("/memory/", remote));
        byte[] bytes = {(byte) 0xff, 0x00};
        fs.uploadFiles(CTX, List.of(Map.entry("/memory/a.bin", bytes)));

        var result = fs.move(CTX, "/memory/a.bin", "/memory//a.bin");

        assertTrue(result.isSuccess(), result::error);
        var item = store.get(NS, "a.bin");
        assertNotNull(item);
        assertEquals(1L, item.version(), "a physical same-file move should not rewrite data");
        assertTrue(fs.move(CTX, "/memory///a.bin", "/memory/a.bin").isSuccess());
        assertArrayEquals(bytes, fs.downloadFiles(CTX, List.of("/memory/a.bin")).get(0).content());
        assertFalse(fs.move(CTX, "/memory//missing", "/memory/missing").isSuccess());
    }

    @Test
    void moveWithMultipleLeadingSlashesKeepsDistinctVerbatimSubtrees() {
        InMemoryStore store = new InMemoryStore();
        store.put(NS, "//tree/a.md", Map.of("content", "double"));
        store.put(NS, "/tree/b.md", Map.of("content", "single"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.move(CTX, "//tree", "/archive").isSuccess());

        assertEquals("double", store.get(NS, "/archive/a.md").value().get("content"));
        assertEquals("single", store.get(NS, "/tree/b.md").value().get("content"));
        assertNull(store.get(NS, "//tree/a.md"));
        assertEquals(2, store.size());
    }

    @Test
    void uploadBatchesLegacyProbesAndOnlyChecksCanonicalKeysForExistingAliases() {
        InMemoryStore store = spy(new InMemoryStore());
        store.put(NS, "legacy", Map.of("content", "old"));
        store.put(NS, "both", Map.of("content", "legacy"));
        store.put(NS, "/both", Map.of("content", "old"));
        store.put(NS, "/canonical", Map.of("content", "old"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        byte[] update = "updated".getBytes(StandardCharsets.UTF_8);

        var results =
                fs.uploadFiles(
                        CTX,
                        List.of(
                                Map.entry("/legacy", new byte[0]),
                                Map.entry("both", update),
                                Map.entry("canonical", update),
                                Map.entry("/new", update),
                                Map.entry("legacy", update)));

        assertTrue(results.stream().allMatch(result -> result.isSuccess()));
        verify(store, times(2)).getMany(anyList(), anyList());
        verify(store).getMany(NS, List.of("legacy", "both", "canonical", "new"));
        verify(store).getMany(NS, List.of("/legacy", "/both"));
        assertEquals("updated", store.get(NS, "legacy").value().get("content"));
        assertEquals("updated", store.get(NS, "/both").value().get("content"));
        assertEquals("legacy", store.get(NS, "both").value().get("content"));
        assertEquals("updated", store.get(NS, "/canonical").value().get("content"));
        assertEquals("updated", store.get(NS, "/new").value().get("content"));
        assertNull(store.get(NS, "/legacy"));
        assertEquals(5, store.size());
    }

    @Test
    void remoteOnlyMoveChecksEveryFinalKeyBeforeWriting() {
        var store =
                new InMemoryStore() {
                    @Override
                    public void validateAddress(List<String> ns, String key) {
                        if (key.length() > 16)
                            throw new IllegalArgumentException("too wide: " + key);
                    }
                };
        var fs = new RemoteFilesystem(store, rc -> NS, rc -> true, true);
        for (String key : List.of("/src/a", "/src/longer.txt", "archive/a")) {
            store.put(NS, key, Map.of("content", key));
        }
        var before = store.search(NS, 10, 0);
        assertEquals(
                "too wide: /archive/longer.txt",
                assertThrows(IllegalArgumentException.class, () -> fs.move(CTX, "src", "archive"))
                        .getMessage());
        assertEquals(before, store.search(NS, 10, 0));
    }

    @Test
    void subtreeMoveBatchesDestinationProbesAndPreservesKeyPrecedence() {
        InMemoryStore store = spy(new InMemoryStore());
        store.put(NS, "/src/a", Map.of("content", "a"));
        store.put(NS, "src/b", Map.of("content", "legacy source"));
        store.put(NS, "/src/b", Map.of("content", "b"));
        store.put(NS, "/src/c", Map.of("content", "c"));
        store.put(NS, "dst/a", Map.of("content", "old"));
        store.put(NS, "dst/b", Map.of("content", "shadowed"));
        store.put(NS, "/dst/b", Map.of("content", "old"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        assertTrue(fs.move(CTX, "/src", "/dst").isSuccess());

        verify(store, times(3)).getMany(anyList(), anyList());
        verify(store).getMany(NS, List.of("dst/a", "dst/b", "dst/c"));
        verify(store).getMany(NS, List.of("/dst/a", "/dst/b"));
        assertEquals("a", store.get(NS, "dst/a").value().get("content"));
        assertEquals("b", store.get(NS, "/dst/b").value().get("content"));
        assertEquals("shadowed", store.get(NS, "dst/b").value().get("content"));
        assertEquals("c", store.get(NS, "/dst/c").value().get("content"));
        assertEquals(4, store.size());
    }

    @Test
    void normalizingStoreDoesNotReadDestinationsForUploadOrMove() {
        InMemoryStore store = spy(new NormalizingStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        byte[] content = "data".getBytes(StandardCharsets.UTF_8);
        fs.uploadFiles(CTX, List.of(Map.entry("/src/a", content), Map.entry("src/b", content)));
        verify(store, never()).getMany(anyList(), anyList());

        assertTrue(fs.move(CTX, "/src", "///dst").isSuccess());

        verify(store, times(1)).getMany(anyList(), anyList());
        verify(store).getMany(NS, List.of("src", "src/a", "src/b"));
        assertEquals("data", store.get(NS, "dst/a").value().get("content"));
        assertEquals("data", store.get(NS, "dst/b").value().get("content"));
        assertEquals(2, store.size());
    }
}
