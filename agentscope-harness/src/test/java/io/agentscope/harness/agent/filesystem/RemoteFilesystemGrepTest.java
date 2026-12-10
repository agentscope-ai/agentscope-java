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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Verifies multi-node reads: what one replica writes is visible to another, because every read goes
 * to the shared store rather than to node-local state.
 */
class RemoteFilesystemGrepTest {

    private static final RuntimeContext CTX = RuntimeContext.empty();

    @Test
    void grep_findsContentWrittenBySiblingInstance() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem nodeA = new RemoteFilesystem(store, List.of("shared"));
        RemoteFilesystem nodeB = new RemoteFilesystem(store, List.of("shared"));

        assertTrue(nodeA.write(CTX, "/memory/notes.md", "hello SENTINEL world").isSuccess());

        GrepResult result = nodeB.grep(CTX, "SENTINEL", "/", null);
        assertTrue(result.isSuccess());
        assertEquals(1, result.matches().size());
        assertEquals("/memory/notes.md", result.matches().get(0).path());
        assertEquals("hello SENTINEL world", result.matches().get(0).text());
    }

    @Test
    void ls_readsTheDirectoryInOneBatch() {
        InMemoryStore store = spy(new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, List.of("shared"));
        for (int i = 0; i < 1200; i++) {
            store.put(List.of("shared"), "/memory/f" + i + ".md", Map.of("content", "x"));
        }

        assertEquals(1200, fs.ls(CTX, "/memory").entries().size());
        // One batch per listing: splitting a large key set into statements is the store's job,
        // because only the store knows its own bind-parameter cap.
        verify(store, times(1)).getMany(anyList(), anyList());
        verify(store, never()).get(anyList(), anyString());
    }

    @Test
    void ls_rootListsBothStoredKeyShapes() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, List.of("shared"));
        assertTrue(fs.write(CTX, "/a.md", "absolute").isSuccess());
        // Older WorkspaceManager writes used relative keys, so both shapes can coexist.
        store.put(List.of("shared"), "b.md", Map.of("content", "relative"));

        TreeSet<String> paths = new TreeSet<>();
        for (FileInfo info : fs.ls(CTX, "/").entries()) {
            if (!info.isDirectory()) {
                paths.add(info.path());
            }
        }
        assertEquals(new TreeSet<>(List.of("/a.md", "b.md")), paths);
    }

    @Test
    void ls_showsSiblingWritesAndHidesSiblingDeletes() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem nodeA = new RemoteFilesystem(store, List.of("shared"));
        RemoteFilesystem nodeB = new RemoteFilesystem(store, List.of("shared"));

        assertTrue(nodeA.write(CTX, "/memory/a.md", "from A").isSuccess());
        assertTrue(nodeB.write(CTX, "/memory/b.md", "from B").isSuccess());

        List<String> names =
                nodeA.ls(CTX, "memory/").entries().stream().map(e -> e.path()).sorted().toList();
        assertEquals(List.of("/memory/a.md", "/memory/b.md"), names);

        nodeB.delete(CTX, "/memory/a.md");
        List<String> afterDelete =
                nodeA.ls(CTX, "memory/").entries().stream().map(e -> e.path()).toList();
        assertEquals(List.of("/memory/b.md"), afterDelete);
        assertTrue(!nodeA.exists(CTX, "memory/a.md"));
    }

    @Test
    void grep_globWithoutDirectoryPrefixStillMatchesTopLevelFiles() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, List.of("shared"));
        assertTrue(fs.write(CTX, "/notes.md", "top NEEDLE").isSuccess());
        assertTrue(fs.write(CTX, "/memory/deep.md", "deep NEEDLE").isSuccess());
        assertTrue(fs.write(CTX, "/memory/skip.txt", "txt NEEDLE").isSuccess());

        // "**/x" needs a separator to match, which a top-level file does not have.
        GrepResult result = fs.grep(CTX, "NEEDLE", "/", "**/*.md");

        assertTrue(result.isSuccess());
        assertEquals(
                List.of("/memory/deep.md", "/notes.md"),
                result.matches().stream().map(match -> match.path()).sorted().toList());
    }

    @Test
    void grep_onAFilePathSearchesThatFile() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, List.of("shared"));
        assertTrue(fs.write(CTX, "/memory/notes.md", "first\nneedle here").isSuccess());
        assertTrue(fs.write(CTX, "/memory/other.md", "needle elsewhere").isSuccess());
        // A legacy key written without the leading slash.
        store.put(List.of("shared"), "memory/relative.md", Map.of("content", "needle too"));

        GrepResult result = fs.grep(CTX, "needle", "/memory/notes.md", null);
        assertEquals(List.of("/memory/notes.md"), paths(result));

        // Both stored shapes resolve when the caller uses the canonical one; a match reports the
        // key as stored.
        assertEquals(
                List.of("memory/relative.md"),
                paths(fs.grep(CTX, "needle", "/memory/relative.md", null)));
        assertEquals(List.of(), paths(fs.grep(CTX, "needle", "/memory/missing.md", null)));
    }

    @Test
    void grep_onAPathThatIsBothFileAndDirectorySearchesBoth() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, List.of("shared"));
        assertTrue(fs.write(CTX, "/memory", "needle in exact file").isSuccess());
        assertTrue(fs.write(CTX, "/memory/notes.md", "needle in child").isSuccess());

        assertEquals(
                List.of("/memory", "/memory/notes.md"),
                paths(fs.grep(CTX, "needle", "/memory", null)).stream().sorted().toList());
        assertEquals(List.of("/memory/notes.md"), paths(fs.grep(CTX, "needle", "/memory", "*.md")));
        assertEquals(List.of(), paths(fs.grep(CTX, "needle", "/memory", "*.txt")));
    }

    private static List<String> paths(GrepResult result) {
        return result.matches().stream().map(match -> match.path()).toList();
    }
}
