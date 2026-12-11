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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies delete / move / exists on all {@link AbstractFilesystem} implementations.
 *
 * <p>LocalFilesystem is tested in non-virtual mode; paths are workspace-relative (no leading '/').
 * RemoteFilesystem uses leading-slash keys matching its internal convention.
 */
class FilesystemDeleteMoveExistsTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    // ================================================================
    // LocalFilesystem — non-virtual mode, relative paths (no leading '/')
    // ================================================================

    @Test
    void local_exists_true(@TempDir Path tmp) throws Exception {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        Files.writeString(tmp.resolve("file.txt"), "hello");

        assertTrue(fs.exists(RT, "file.txt"));
    }

    @Test
    void local_exists_false(@TempDir Path tmp) {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        assertFalse(fs.exists(RT, "nonexistent.txt"));
    }

    @Test
    void local_delete_file(@TempDir Path tmp) throws Exception {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        Path f = Files.writeString(tmp.resolve("del.txt"), "data");

        WriteResult result = fs.delete(RT, "del.txt");
        assertTrue(result.isSuccess());
        assertFalse(Files.exists(f));
    }

    @Test
    void local_delete_idempotent(@TempDir Path tmp) {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        WriteResult result = fs.delete(RT, "ghost.txt");
        assertTrue(result.isSuccess(), "deleting nonexistent should succeed (idempotent)");
    }

    @Test
    void local_delete_directory_recursive(@TempDir Path tmp) throws Exception {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        Path dir = tmp.resolve("subdir");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("a.txt"), "a");
        Files.writeString(dir.resolve("b.txt"), "b");

        WriteResult result = fs.delete(RT, "subdir");
        assertTrue(result.isSuccess());
        assertFalse(Files.exists(dir));
    }

    @Test
    void local_move_file(@TempDir Path tmp) throws Exception {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        Files.writeString(tmp.resolve("src.txt"), "content");

        WriteResult result = fs.move(RT, "src.txt", "dst.txt");
        assertTrue(result.isSuccess());
        assertFalse(Files.exists(tmp.resolve("src.txt")));
        assertTrue(Files.exists(tmp.resolve("dst.txt")));
    }

    @Test
    void local_move_missingSource(@TempDir Path tmp) {
        LocalFilesystem fs = new LocalFilesystem(tmp);
        WriteResult result = fs.move(RT, "missing.txt", "dst.txt");
        assertFalse(result.isSuccess());
    }

    // ================================================================
    // RemoteFilesystem — keys follow leading-slash convention
    // ================================================================

    private static InMemoryStore storeWith(String path, String content) {
        InMemoryStore s = new InMemoryStore();
        s.put(List.of("ns"), path, Map.of("content", content, "encoding", "utf-8"));
        return s;
    }

    @Test
    void store_exists_true() {
        InMemoryStore s = storeWith("/file.txt", "hello");
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.exists(RT, "/file.txt"));
    }

    @Test
    void store_exists_false() {
        RemoteFilesystem fs = new RemoteFilesystem(new InMemoryStore(), List.of("ns"));
        assertFalse(fs.exists(RT, "/nope.txt"));
    }

    @Test
    void store_delete_file() {
        InMemoryStore s = storeWith("/file.txt", "hello");
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        WriteResult result = fs.delete(RT, "/file.txt");
        assertTrue(result.isSuccess());
        assertNull(s.get(List.of("ns"), "/file.txt"));
    }

    @Test
    void store_delete_idempotent() {
        RemoteFilesystem fs = new RemoteFilesystem(new InMemoryStore(), List.of("ns"));
        WriteResult result = fs.delete(RT, "/ghost.txt");
        assertTrue(result.isSuccess());
    }

    @Test
    void store_existsAcceptsEitherKeyShape() {
        InMemoryStore s = new InMemoryStore();
        s.put(List.of("ns"), "memory/relative.md", Map.of("content", "x"));
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.exists(RT, "/memory/relative.md"));
        assertTrue(fs.exists(RT, "memory/relative.md"));
        assertFalse(fs.exists(RT, "/memory/missing.md"));
    }

    @Test
    void store_move_file() {
        InMemoryStore s = storeWith("/src.txt", "data");
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        WriteResult result = fs.move(RT, "/src.txt", "/dst.txt");
        assertTrue(result.isSuccess());
        assertNull(s.get(List.of("ns"), "/src.txt"));
        assertNotNull(s.get(List.of("ns"), "/dst.txt"));
    }

    @Test
    void store_move_subtreeToRootDoesNotDoubleTheSlash() {
        InMemoryStore s = storeWith("/memory/src.txt", "data");
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.move(RT, "/memory", "/").isSuccess());

        assertNull(s.get(List.of("ns"), "/memory/src.txt"));
        assertNotNull(s.get(List.of("ns"), "/src.txt"));
        assertNull(s.get(List.of("ns"), "//src.txt"));
    }

    @Test
    void store_move_missingSource() {
        RemoteFilesystem fs = new RemoteFilesystem(new InMemoryStore(), List.of("ns"));
        WriteResult result = fs.move(RT, "/missing.txt", "/dst.txt");
        assertFalse(result.isSuccess());
    }

    @Test
    void store_exists_root_isTrueForEitherKeyShape() {
        InMemoryStore relative = new InMemoryStore();
        relative.put(List.of("ns"), "memory/a.md", Map.of("content", "x", "encoding", "utf-8"));
        assertTrue(new RemoteFilesystem(relative, List.of("ns")).exists(RT, "/"));

        InMemoryStore slashed = storeWith("/memory/a.md", "x");
        assertTrue(new RemoteFilesystem(slashed, List.of("ns")).exists(RT, "/"));
    }

    @Test
    void store_delete_removesSubtreeInBothKeyShapes() {
        InMemoryStore s = new InMemoryStore();
        s.put(List.of("ns"), "memory/a.md", Map.of("content", "a", "encoding", "utf-8"));
        s.put(List.of("ns"), "/memory/nested/b.md", Map.of("content", "b", "encoding", "utf-8"));
        s.put(List.of("ns"), "other/c.md", Map.of("content", "c", "encoding", "utf-8"));
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.delete(RT, "/memory").isSuccess());
        assertNull(s.get(List.of("ns"), "memory/a.md"));
        assertNull(s.get(List.of("ns"), "/memory/nested/b.md"));
        assertNotNull(s.get(List.of("ns"), "other/c.md"));
    }

    @Test
    void store_delete_root_keepsTheNamespace() {
        InMemoryStore s = storeWith("/memory/a.md", "x");
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.delete(RT, "/").isSuccess());
        assertNotNull(s.get(List.of("ns"), "/memory/a.md"));
    }

    @Test
    void store_move_rewritesRelativeKeysUnderTheTarget() {
        InMemoryStore s = new InMemoryStore();
        s.put(List.of("ns"), "memory/a.md", Map.of("content", "a", "encoding", "utf-8"));
        RemoteFilesystem fs = new RemoteFilesystem(s, List.of("ns"));

        assertTrue(fs.move(RT, "/memory", "/archive").isSuccess());
        assertNull(s.get(List.of("ns"), "memory/a.md"));
        assertNotNull(s.get(List.of("ns"), "/archive/a.md"));
    }

    // ================================================================
    // CompositeFilesystem — routed operations
    // ================================================================

    @Test
    void composite_exists_routedToStore(@TempDir Path tmp) {
        InMemoryStore s = storeWith("/MEMORY.md", "mem");
        RemoteFilesystem storeFsys = new RemoteFilesystem(s, List.of("ns"));
        LocalFilesystem local = new LocalFilesystem(tmp);

        CompositeFilesystem fs = new CompositeFilesystem(local, Map.of("MEMORY.md", storeFsys));

        assertTrue(fs.exists(RT, "MEMORY.md"));
        assertFalse(fs.exists(RT, "notExist.txt"));
    }

    @Test
    void composite_delete_routedToStore(@TempDir Path tmp) {
        InMemoryStore s = storeWith("/MEMORY.md", "mem");
        RemoteFilesystem storeFsys = new RemoteFilesystem(s, List.of("ns"));
        LocalFilesystem local = new LocalFilesystem(tmp);

        CompositeFilesystem fs = new CompositeFilesystem(local, Map.of("MEMORY.md", storeFsys));

        WriteResult result = fs.delete(RT, "MEMORY.md");
        assertTrue(result.isSuccess());
        assertNull(s.get(List.of("ns"), "/MEMORY.md"));
    }

    // ================================================================
    // CompositeFilesystem — cross-backend move (store → local)
    // ================================================================

    @Test
    void compositeRejectsStoreToLocalMoveBeforeEitherFileChanges(@TempDir Path tmp)
            throws Exception {
        InMemoryStore s = new InMemoryStore();
        List<String> ns = List.of("ns");
        s.put(ns, "/2025-01-01.md", Map.of("content", "diary", "encoding", "utf-8"));
        var fs =
                new CompositeFilesystem(
                        new LocalFilesystem(tmp), Map.of("/memory/", new RemoteFilesystem(s, ns)));
        Path destination = Files.writeString(tmp.resolve("existing.md"), "local data");

        var result = fs.move(RT, "/memory/2025-01-01.md", "existing.md");

        assertFalse(result.isSuccess());
        assertTrue(result.error().contains("across routes"), result::error);
        assertEquals("diary", s.get(ns, "/2025-01-01.md").value().get("content"));
        assertEquals("local data", Files.readString(destination));
    }

    @Test
    void compositeRetainsTheHistoricalDestinationKeyForDurableReplay() {
        var store =
                new InMemoryStore() {
                    @Override
                    public boolean requiresLegacyFilesystemReplay() {
                        return true;
                    }
                };
        var source = new RemoteFilesystem(store, List.of("source"));
        var target = new RemoteFilesystem(store, List.of("target"));
        var composite =
                new CompositeFilesystem(
                        new BakedContextFilesystem(target, RT), Map.of("/from/", source));
        assertTrue(source.write(RT, "/file.txt", "payload").isSuccess());

        assertTrue(composite.move(RT, "/from/file.txt", "output.txt").isSuccess());
        assertNotNull(store.get(List.of("target"), "output.txt"));
        assertNull(store.get(List.of("target"), "/output.txt"));
        assertNull(store.get(List.of("source"), "/file.txt"));
    }

    @Test
    void compositeReplayPreservesKeySpellingOnAnOrdinaryRemoteRoute() {
        var durableStore =
                new InMemoryStore() {
                    @Override
                    public boolean requiresLegacyFilesystemReplay() {
                        return true;
                    }
                };
        var ordinaryStore = storeWith("/source.txt", "canonical bytes");
        var durable = new RemoteFilesystem(durableStore);
        var ordinary =
                new BakedContextFilesystem(new RemoteFilesystem(ordinaryStore, List.of("ns")), RT);
        var fs = new CompositeFilesystem(ordinary, Map.of("/durable/", durable));

        // This historical call did not find the slash-prefixed key, and therefore wrote nothing.
        assertFalse(fs.move(RT, "source.txt", "/durable/target.txt").isSuccess());
        assertEquals(0, durableStore.size());
        assertNotNull(ordinaryStore.get(List.of("ns"), "/source.txt"));

        assertTrue(durable.write(RT, "/from.txt", "payload").isSuccess());
        assertTrue(fs.move(RT, "/durable/from.txt", "output.txt").isSuccess());
        assertNotNull(ordinaryStore.get(List.of("ns"), "output.txt"));
        assertNull(ordinaryStore.get(List.of("ns"), "/output.txt"));
    }

    @Test
    void compositeReplayPreservesNestedExactRouteDescendants() {
        var durableStore =
                new InMemoryStore() {
                    @Override
                    public boolean requiresLegacyFilesystemReplay() {
                        return true;
                    }
                };
        var ordinaryStore = new InMemoryStore();
        ordinaryStore.put(List.of("root"), "/file.txt", Map.of("content", "historical source"));
        ordinaryStore.put(
                List.of("default"), "/AGENTS.md/file.txt", Map.of("content", "other file"));
        var inner =
                new CompositeFilesystem(
                        new RemoteFilesystem(ordinaryStore, List.of("default")),
                        Map.of("AGENTS.md", new RemoteFilesystem(ordinaryStore, List.of("root"))));
        var target = new RemoteFilesystem(durableStore);
        var fs =
                new CompositeFilesystem(
                        target, Map.of("/nested/", new BakedContextFilesystem(inner, RT)));

        var moved = fs.move(RT, "/nested/AGENTS.md/file.txt", "target.txt");

        assertTrue(moved.isSuccess(), moved::error);
        assertEquals(
                "historical source",
                durableStore.get(List.of("filesystem"), "target.txt").value().get("content"));
        assertNull(ordinaryStore.get(List.of("root"), "/file.txt"));
        assertNotNull(ordinaryStore.get(List.of("default"), "/AGENTS.md/file.txt"));
        assertFalse(inner.exists(RT, "AGENTS.md/file.txt/child"));
        assertSame(inner.getDefaultBackend(), inner.filesystemFor("AGENTS.md/file.txt"));
    }

    @Test
    void compositeRetainsHistoricalEffectsThroughARoutedSandbox() {
        var store =
                new InMemoryStore() {
                    @Override
                    public boolean requiresLegacyFilesystemReplay() {
                        return true;
                    }
                };
        var source = new RemoteFilesystem(new InMemoryStore());
        var target = new RemoteFilesystem(store, List.of("target"));
        var inner =
                new RoutedSandboxFilesystem(
                        new SandboxBackedFilesystem(), Map.of("/durable/", target));
        var outer = new CompositeFilesystem(source, Map.of("/routes/", inner));
        assertTrue(source.write(RT, "/source.txt", "source").isSuccess());
        assertTrue(target.write(RT, "file.txt", "old raw alias").isSuccess());

        var result = outer.move(RT, "/source.txt", "/routes/durable/file.txt");

        assertTrue(result.isSuccess(), result::error);
        assertEquals("source", target.read(RT, "/file.txt", 0, 0).fileData().content());
        assertEquals("old raw alias", target.read(RT, "file.txt", 0, 0).fileData().content());
        assertFalse(source.exists(RT, "/source.txt"));
    }
}
