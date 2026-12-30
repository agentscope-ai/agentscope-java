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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.calls;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.tool.FilesystemTool;
import io.agentscope.harness.agent.workspace.WorkspacePathNormalizer;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RemoteFilesystemBoundaryTest {

    private static final RuntimeContext CTX = RuntimeContext.empty();
    private static final List<String> NS = List.of("boundary");

    @Test
    void readsValuesInBoundedBatchesAcrossFileQueries() {
        var batches = new ArrayList<Integer>();
        var store =
                new InMemoryStore() {
                    @Override
                    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
                        batches.add(keys.size());
                        return super.getMany(namespace, keys);
                    }
                };
        var fs = new RemoteFilesystem(store, NS);
        int count = KeyBatches.MAX_KEYS_PER_STATEMENT + 1;
        for (int i = 0; i < count; i++) {
            assertTrue(fs.write(CTX, "docs/" + i + ".md", "contents").isSuccess());
        }

        assertEquals(count, fs.ls(CTX, "docs").entries().size());
        assertEquals(count, fs.glob(CTX, "*.md", "docs").matches().size());
        assertTrue(fs.grep(CTX, "not present", "docs", "*.md").matches().isEmpty());
        assertEquals(
                List.of(
                        KeyBatches.MAX_KEYS_PER_STATEMENT, 1,
                        KeyBatches.MAX_KEYS_PER_STATEMENT, 1,
                        KeyBatches.MAX_KEYS_PER_STATEMENT, 1),
                batches);
    }

    @Test
    void directoryMoveDoesNotSendAnUnboundedSourceRead() {
        InMemoryStore store =
                new InMemoryStore() {
                    @Override
                    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
                        assertTrue(keys.size() <= KeyBatches.MAX_KEYS_PER_STATEMENT);
                        return super.getMany(namespace, keys);
                    }
                };
        var fs = new RemoteFilesystem(store, NS);
        for (int i = 0; i <= KeyBatches.MAX_KEYS_PER_STATEMENT; i++) {
            store.put(NS, "/source/" + i + ".md", Map.of("content", "value"));
        }

        assertTrue(fs.move(CTX, "/source", "/target").isSuccess());
        assertFalse(fs.exists(CTX, "/source"));
        assertEquals(KeyBatches.MAX_KEYS_PER_STATEMENT + 1, fs.ls(CTX, "/target").entries().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"move", "delete"})
    void directoryMutationsFinishListingAfterShortPages(String operation) {
        List<Integer> offsets = new ArrayList<>();
        InMemoryStore store =
                new InMemoryStore() {
                    @Override
                    public List<String> listKeys(
                            List<String> namespace, String prefix, int limit, int offset) {
                        if ("/src/".equals(prefix)) {
                            offsets.add(offset);
                        }
                        return super.listKeys(namespace, prefix, Math.min(limit, 2), offset);
                    }
                };
        var fs = new RemoteFilesystem(store, NS);
        List<String> files = List.of("a", "b", "c");
        for (String file : files) {
            store.put(NS, "/src/" + file, Map.of("content", file));
        }
        store.put(NS, "/src-other/untouched", Map.of("content", "outside"));

        boolean move = "move".equals(operation);
        var result = move ? fs.move(CTX, "/src", "/dst") : fs.delete(CTX, "/src");

        assertTrue(result.isSuccess(), result::error);
        for (String file : files) {
            assertNull(store.get(NS, "/src/" + file), "source " + file + " should be removed");
            var destination = store.get(NS, "/dst/" + file);
            if (move) {
                assertEquals(Map.of("content", file), destination.value());
            } else {
                assertNull(destination);
            }
        }
        assertEquals(Map.of("content", "outside"), store.get(NS, "/src-other/untouched").value());
        assertEquals(List.of(0, 2, 3), offsets);
    }

    static Stream<String> invalidPaths() {
        return Stream.of(
                null,
                "",
                " \t",
                "..",
                "../orphan.md",
                "/../orphan.md",
                "notes/../orphan.md",
                "notes/..",
                "notes\\..\\orphan.md",
                "..\\orphan.md",
                "/notes/..\\orphan.md",
                "notes//../orphan.md");
    }

    static Stream<Arguments> pointOperations() {
        return Stream.of("read", "write", "edit")
                .flatMap(operation -> invalidPaths().map(path -> Arguments.of(operation, path)));
    }

    @ParameterizedTest(name = "{0} rejects unsafe path [{1}]")
    @MethodSource("pointOperations")
    void pointOperationsRejectUnsafePathsBeforeStoreAccess(String operation, String path) {
        InMemoryStore store = spy(new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        if (!"write".equals(operation)) {
            String key = path == null || path.startsWith("/") ? path : "/" + path;
            store.put(NS, key, Map.of("content", "original"));
        }
        clearInvocations(store);

        Executable call =
                switch (operation) {
                    case "read" -> () -> fs.read(CTX, path, 0, 0);
                    case "write" -> () -> fs.write(CTX, path, "new");
                    case "edit" -> () -> fs.edit(CTX, path, "original", "edited", false);
                    default -> throw new AssertionError(operation);
                };
        assertThrows(IllegalArgumentException.class, call);
        verifyNoInteractions(store);
    }

    @ParameterizedTest
    @MethodSource("invalidPaths")
    void invalidTransfersReturnFailuresWithoutStoreAccess(String path) {
        InMemoryStore store = spy(new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        clearInvocations(store);

        assertFalse(
                fs.uploadFiles(CTX, List.of(new SimpleImmutableEntry<>(path, new byte[0])))
                        .get(0)
                        .isSuccess());
        assertFalse(
                fs.downloadFiles(CTX, java.util.Collections.singletonList(path))
                        .get(0)
                        .isSuccess());

        verifyNoInteractions(store);
    }

    @Test
    void aNormalizingStoreCannotSkipUploadValidation() {
        InMemoryStore store = spy(new NormalizingStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        clearInvocations(store);

        assertFalse(
                fs.uploadFiles(CTX, List.of(Map.entry("../orphan.md", new byte[0])))
                        .get(0)
                        .isSuccess());

        verifyNoInteractions(store);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../orphan.md", "/notes/../orphan.md", "notes\\..\\orphan.md"})
    void directoryQueriesRejectTraversal(String path) {
        InMemoryStore store = spy(new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        clearInvocations(store);

        assertThrows(IllegalArgumentException.class, () -> fs.ls(CTX, path));
        assertThrows(IllegalArgumentException.class, () -> fs.grep(CTX, "needle", path, null));
        assertThrows(IllegalArgumentException.class, () -> fs.glob(CTX, "*.md", path));
        assertThrows(IllegalArgumentException.class, () -> fs.exists(CTX, path));
        verifyNoInteractions(store);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../orphan.md", "/notes/../orphan.md", "notes\\..\\orphan.md"})
    void toolCallsRejectTraversalAfterWorkspacePrefixStripping(String path) {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        for (FilesystemTool tool :
                List.of(
                        new FilesystemTool(fs),
                        new FilesystemTool(fs, WorkspacePathNormalizer.of("/workspace")))) {
            for (String callerPath : List.of(path, "/workspace/" + path)) {
                assertThrows(
                        IllegalArgumentException.class, () -> tool.readFile(CTX, callerPath, 0, 0));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> tool.writeFile(CTX, callerPath, "original"));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> tool.editFile(CTX, callerPath, "original", "edited", false));
                assertThrows(IllegalArgumentException.class, () -> tool.listFiles(CTX, callerPath));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> tool.grepFiles(CTX, "needle", callerPath, null));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> tool.globFiles(CTX, "*.md", callerPath));
            }
        }
        assertEquals(0, store.size());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "notes.md",
                "/notes.md",
                "//notes.md",
                "/",
                ".",
                "notes\\file.md",
                "notes/..hidden.md",
                "notes/.../file.md",
                "notes/%2e%2e/file.md",
                "notes/\uFF0E\uFF0E/file.md",
                "\u8BB0\u5F55/\u6587\u4EF6.md"
            })
    void validationDoesNotRewriteAcceptedKeySpellings(String path) {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        String key = path.startsWith("/") ? path : "/" + path;

        assertTrue(fs.write(CTX, path, "original").isSuccess());
        assertEquals("original", fs.read(CTX, path, 0, 0).fileData().content());
        assertTrue(fs.edit(CTX, path, "original", "edited", false).isSuccess());
        byte[] uploaded = "uploaded".getBytes(StandardCharsets.UTF_8);
        assertTrue(fs.uploadFiles(CTX, List.of(Map.entry(path, uploaded))).get(0).isSuccess());
        assertArrayEquals(uploaded, fs.downloadFiles(CTX, List.of(path)).get(0).content());
        assertEquals("uploaded", store.get(NS, key).value().get("content"));
        assertEquals(1, store.size());
    }

    @Test
    void optionalDirectoryRootsAndExistsKeepTheirExistingDefaults() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        assertTrue(fs.write(CTX, "/note.md", "needle").isSuccess());
        for (String root : new String[] {null, "", " \t", "/", "."}) {
            assertEquals(1, fs.ls(CTX, root).entries().size());
            assertEquals(1, fs.grep(CTX, "needle", root, null).matches().size());
            assertEquals(1, fs.glob(CTX, "*.md", root).matches().size());
        }
        assertFalse(fs.exists(CTX, null));
        assertFalse(fs.exists(CTX, ""));
        assertFalse(fs.exists(CTX, " \t"));
        assertTrue(fs.exists(CTX, "/"));
        assertTrue(fs.delete(CTX, "/").isSuccess());
        assertEquals("needle", fs.read(CTX, "/note.md", 0, 0).fileData().content());
    }

    static Stream<Arguments> paging() {
        return Stream.of(
                Arguments.of(1, Integer.MAX_VALUE, "second\nthird\n"),
                Arguments.of(2, Integer.MAX_VALUE, "third\n"),
                Arguments.of(1, 1, "second"),
                Arguments.of(-1, Integer.MAX_VALUE, "first\nsecond\nthird\n"),
                Arguments.of(Integer.MIN_VALUE, 1, "first"),
                Arguments.of(1, 0, "second\nthird\n"),
                Arguments.of(1, -1, "second\nthird\n"),
                Arguments.of(1, Integer.MIN_VALUE, "second\nthird\n"),
                Arguments.of(3, Integer.MAX_VALUE, ""));
    }

    @ParameterizedTest
    @MethodSource("paging")
    void pagingReturnsTheRequestedRemainingLines(int offset, int limit, String expected) {
        RemoteFilesystem fs = new RemoteFilesystem(new InMemoryStore(), NS);
        assertTrue(fs.write(CTX, "/lines.md", "first\nsecond\nthird\n").isSuccess());

        ReadResult result = fs.read(CTX, "/lines.md", offset, limit);

        assertTrue(result.isSuccess(), result::error);
        assertEquals(expected, result.fileData().content());
        FilesystemTool tool = new FilesystemTool(fs);
        assertEquals(
                expected,
                ((TextBlock) tool.readFile(CTX, "/lines.md", offset, limit).getOutput().get(0))
                        .getText());
    }

    @ParameterizedTest
    @ValueSource(ints = {4, Integer.MAX_VALUE})
    void pagingBeyondTheLastLineStillFails(int offset) {
        RemoteFilesystem fs = new RemoteFilesystem(new InMemoryStore(), NS);
        fs.write(CTX, "/lines.md", "first\nsecond\nthird\n");

        ReadResult result = fs.read(CTX, "/lines.md", offset, Integer.MAX_VALUE);

        assertFalse(result.isSuccess());
        assertEquals("Line offset " + offset + " exceeds file length (4 lines)", result.error());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalPointOperationsKeepRawKeysAndStoreCallOrder(boolean durableStore) {
        InMemoryStore store = spy(durableStore ? new LegacyReplayStore() : new InMemoryStore());
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);
        String path = "notes/../historical.md";
        store.put(NS, "/" + path, Map.of("content", "canonical shadow"));
        clearInvocations(store);

        Runnable replay =
                () -> {
                    assertTrue(fs.write(CTX, path, "original").isSuccess());
                    assertEquals("original", fs.read(CTX, path, 0, 0).fileData().content());
                    assertTrue(fs.edit(CTX, path, "original", "edited", false).isSuccess());
                    byte[] uploaded = "uploaded".getBytes(StandardCharsets.UTF_8);
                    assertTrue(
                            fs.uploadFiles(CTX, List.of(Map.entry(path, uploaded)))
                                    .get(0)
                                    .isSuccess());
                    assertArrayEquals(
                            uploaded, fs.downloadFiles(CTX, List.of(path)).get(0).content());
                };
        if (durableStore) {
            replay.run();
        } else {
            RemoteFilesystem.withLegacyKeySemantics(
                    () -> {
                        replay.run();
                        return null;
                    });
        }

        var order = inOrder(store);
        order.verify(store).putIfVersion(eq(NS), eq(path), anyMap(), eq(0L));
        order.verify(store, calls(2)).get(NS, path);
        order.verify(store).putIfVersion(eq(NS), eq(path), anyMap(), eq(1L));
        order.verify(store).put(eq(NS), eq(path), anyMap());
        order.verify(store).get(NS, path);
        order.verifyNoMoreInteractions();
        assertEquals("canonical shadow", store.get(NS, "/" + path).value().get("content"));
        assertEquals(3L, store.get(NS, path).version());
        if (!durableStore) {
            assertThrows(IllegalArgumentException.class, () -> fs.read(CTX, path, 0, 0));
            assertTrue(fs.write(CTX, "modern.md", "modern").isSuccess());
            assertNull(store.get(NS, "modern.md"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalPagingKeepsItsOriginalResult(boolean durableStore) {
        InMemoryStore store = durableStore ? new LegacyReplayStore() : new InMemoryStore();
        store.put(NS, "lines.md", Map.of("content", "first\nsecond"));
        RemoteFilesystem fs = new RemoteFilesystem(store, NS);

        ReadResult result =
                durableStore
                        ? fs.read(CTX, "lines.md", 1, Integer.MAX_VALUE)
                        : RemoteFilesystem.withLegacyKeySemantics(
                                () -> fs.read(CTX, "lines.md", 1, Integer.MAX_VALUE));

        assertTrue(result.isSuccess(), result::error);
        assertEquals("", result.fileData().content());
    }

    @Test
    void historicalMoveUsesSearchOrderOnAStoreWithDifferentlyOrderedKeyListing() {
        InMemoryStore store = spy(new InMemoryStore());
        store.put(NS, "dir/a", Map.of("content", "relative"));
        store.put(NS, "/dir/a", Map.of("content", "absolute"));
        var historicalOrder = List.of(store.get(NS, "dir/a"), store.get(NS, "/dir/a"));
        when(store.search(NS, 100, 0)).thenReturn(historicalOrder);
        var fs = new RemoteFilesystem(store, NS);

        assertTrue(
                RemoteFilesystem.withLegacyKeySemantics(() -> fs.move(CTX, "/dir", "/archive"))
                        .isSuccess());
        assertEquals("absolute", store.get(NS, "/archive/a").value().get("content"));
    }

    private static class LegacyReplayStore extends InMemoryStore {
        @Override
        public boolean requiresLegacyFilesystemReplay() {
            return true;
        }
    }
}
