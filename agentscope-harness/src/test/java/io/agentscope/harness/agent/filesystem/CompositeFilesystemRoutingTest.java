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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class CompositeFilesystemRoutingTest {

    private static final RuntimeContext CTX = RuntimeContext.empty();

    @TempDir Path tmp;

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote"})
    void mountedChildrenMakeTheirParentDirectoriesVisible(String kind) throws Exception {
        var ordinary = backend(kind, "ordinary");
        var mounted = backend("remote", "mounted");
        var fs = new CompositeFilesystem(ordinary, Map.of("docs/private/", mounted));
        assertTrue(fs.write(CTX, "docs/private/note.md", "mounted").isSuccess());

        var listing = fs.ls(CTX, "docs");
        assertTrue(listing.isSuccess(), listing::error);
        assertEquals(
                List.of("docs/private/"), listing.entries().stream().map(FileInfo::path).toList());
        assertTrue(fs.exists(CTX, "docs"));
        assertFalse(fs.exists(CTX, "doc"));
    }

    @Test
    void rootListsImmediateMountAncestorsEvenWhenLocalRootIsMissing() {
        var ordinary = new LocalFilesystem(tmp.resolve("missing"), true);
        var mounted = new RemoteFilesystem(new InMemoryStore());
        var fs =
                new CompositeFilesystem(
                        ordinary, Map.of("docs/private/", mounted, "docs/other/", mounted));

        var listing = fs.ls(CTX, "/");

        assertTrue(listing.isSuccess(), listing::error);
        assertEquals(List.of("docs/"), listing.entries().stream().map(FileInfo::path).toList());
        assertTrue(fs.exists(CTX, "docs"));
        assertTrue(fs.exists(CTX, "docs/private/"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsMovesThatWouldCrossADescendantMount(boolean mountedSource) {
        var ordinary = new RemoteFilesystem(new InMemoryStore(), List.of("ordinary"));
        var mounted = new RemoteFilesystem(new InMemoryStore(), List.of("mounted"));
        String from = mountedSource ? "docs" : "incoming";
        String to = mountedSource ? "archive" : "docs";
        var fs = new CompositeFilesystem(ordinary, Map.of("docs/private/", mounted));
        assertTrue(fs.write(CTX, "docs/private/note.md", "mounted").isSuccess());
        assertTrue(fs.write(CTX, from + "/local.md", "ordinary").isSuccess());

        var result = fs.move(CTX, from, to);

        assertFalse(result.isSuccess());
        assertTrue(fs.exists(CTX, from + "/local.md"));
        assertFalse(fs.exists(CTX, to + "/local.md"));
        assertTrue(fs.exists(CTX, "docs/private/note.md"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ".", "docs/./", "docs//", "docs/./private/note.md"})
    void rejectsEquivalentPathsThatWouldMoveAcrossAMount(String source) {
        var ordinary = mock(AbstractFilesystem.class);
        when(ordinary.move(any(), anyString(), anyString())).thenReturn(WriteResult.ok("archive"));
        var mounted = new RemoteFilesystem(new InMemoryStore());
        var fs = new CompositeFilesystem(ordinary, Map.of("docs/private/", mounted));

        assertFalse(fs.move(CTX, source, "archive").isSuccess());
        assertFalse(fs.move(CTX, "archive", source).isSuccess());

        verify(ordinary, never()).move(any(), anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"remote", "normalized"})
    void exactGrepDoesNotFoldDescendantContentIntoTheNamedFile(String kind) throws Exception {
        var shared = backend(kind, "shared");
        var fs = new CompositeFilesystem(shared, Map.of("scratch/a.md", shared));
        assertTrue(fs.write(CTX, "scratch/a.md", "visible").isSuccess());
        assertTrue(fs.write(CTX, "scratch/a.md/one.md", "HIDDEN one").isSuccess());
        assertTrue(fs.write(CTX, "scratch/a.md/two.md", "HIDDEN two").isSuccess());

        for (String scope : List.of("/", "/scratch/")) {
            var result = fs.grep(CTX, "HIDDEN", scope, "*.md");
            assertTrue(result.isSuccess(), result.error());
            assertEquals(2, result.matches().size(), scope);
            assertEquals(
                    Set.of("scratch/a.md/one.md", "scratch/a.md/two.md"),
                    result.matches().stream()
                            .map(match -> match.path().replaceFirst("^/", ""))
                            .collect(java.util.stream.Collectors.toSet()),
                    scope);
        }
        assertTrue(fs.grep(CTX, "HIDDEN", "/scratch/a.md", "*.md").matches().isEmpty());
        var visible = fs.grep(CTX, "visible", "/scratch/", "*.md");
        assertTrue(visible.isSuccess(), visible.error());
        assertEquals(1, visible.matches().size());
        assertEquals("visible", visible.matches().get(0).text());
        assertEquals(
                "visible",
                fs.read(CTX, visible.matches().get(0).path(), 0, 0).fileData().content());
    }

    static Stream<Arguments> routesAndBackends() {
        return Stream.of("scratch", "/scratch", "scratch/", "/scratch/")
                .flatMap(
                        route ->
                                Stream.of("local", "remote", "normalized")
                                        .map(backend -> Arguments.of(route, backend)));
    }

    private AbstractFilesystem backend(String kind, String name) throws Exception {
        return switch (kind) {
            case "local" ->
                    new LocalFilesystem(Files.createDirectories(tmp.resolve(name)), true, 10, null);
            case "normalized" -> new RemoteFilesystem(new NormalizingStore(), List.of(name));
            default -> new RemoteFilesystem(new InMemoryStore(), List.of(name));
        };
    }

    private CompositeFilesystem seededPrefix(String prefix, String kind) throws Exception {
        var fs =
                new CompositeFilesystem(
                        backend(kind, "default"),
                        Map.of(prefix, backend(kind, "scratch")),
                        null,
                        Set.of(prefix));
        assertTrue(fs.write(CTX, "scratch/a.md", "NEEDLE a").isSuccess());
        assertTrue(fs.write(CTX, "/scratch/b.md", "NEEDLE b").isSuccess());
        return fs;
    }

    private static String directory(String prefix) {
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }

    private static void assertReadable(CompositeFilesystem fs, List<String> paths) {
        assertEquals(2, paths.size());
        assertEquals(2, paths.stream().distinct().count(), paths.toString());
        for (String path : paths) {
            var read = fs.read(CTX, path, 0, 0);
            assertTrue(read.isSuccess(), path + ": " + read.error());
            assertEquals(
                    path.endsWith("a.md") ? "NEEDLE a" : "NEEDLE b", read.fileData().content());
        }
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void routedLsReturnsReadableChildPaths(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.ls(CTX, directory(prefix));
        assertTrue(result.isSuccess(), result.error());
        assertReadable(fs, result.entries().stream().map(FileInfo::path).toList());
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void routedGlobReturnsReadableChildPaths(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.glob(CTX, "*.md", directory(prefix));
        assertTrue(result.isSuccess(), result.error());
        assertReadable(fs, result.matches().stream().map(FileInfo::path).toList());
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void routedGrepReturnsReadableChildPaths(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.grep(CTX, "NEEDLE", directory(prefix), "*.md");
        assertTrue(result.isSuccess(), result.error());
        assertReadable(fs, result.matches().stream().map(GrepMatch::path).toList());
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void rootLsExposesPrefixAsDirectory(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.ls(CTX, "/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(
                List.of(directory(prefix)), result.entries().stream().map(FileInfo::path).toList());
        assertTrue(result.entries().get(0).isDirectory());
        assertReadable(
                fs,
                fs.ls(CTX, result.entries().get(0).path()).entries().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void rootGlobIncludesPrefixChildren(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.glob(CTX, "**/*.md", "/");
        assertTrue(result.isSuccess(), result.error());
        assertReadable(fs, result.matches().stream().map(FileInfo::path).toList());
    }

    @ParameterizedTest
    @MethodSource("routesAndBackends")
    void rootGrepIncludesPrefixChildren(String prefix, String kind) throws Exception {
        var fs = seededPrefix(prefix, kind);
        var result = fs.grep(CTX, "NEEDLE", "/", "*.md");
        assertTrue(result.isSuccess(), result.error());
        assertReadable(fs, result.matches().stream().map(GrepMatch::path).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void rootGlobKeepsRecursiveMatchesAcrossLocalAndMountedDirectories(String kind)
            throws Exception {
        var fs =
                new CompositeFilesystem(
                        backend(kind, "default"), Map.of("memory/", backend(kind, "memory")));
        assertTrue(fs.write(CTX, "notes/a.md", "a").isSuccess());
        assertTrue(fs.write(CTX, "memory/notes/b.md", "b").isSuccess());
        assertTrue(fs.write(CTX, "src/notes/c.md", "c").isSuccess());
        for (String pattern : List.of("notes/*.md", "/notes/*.md", "**/notes/*.md", "*.md")) {
            var result = fs.glob(CTX, pattern, "/");
            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    List.of("memory/notes/b.md", "notes/a.md", "src/notes/c.md"),
                    result.matches().stream()
                            .map(fi -> fi.path().replaceFirst("^/", ""))
                            .sorted()
                            .toList(),
                    pattern);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"docs", "/docs/", "docs/./", "docs//", "C:/docs"})
    void recursiveDeleteRejectsNestedMountBeforeChangingEitherBackend(String path)
            throws Exception {
        var ordinary = backend("local", "ordinary");
        var mounted = backend("remote", "mounted");
        var fs = new CompositeFilesystem(ordinary, Map.of("docs/private/", mounted));
        assertTrue(fs.write(CTX, "docs/ordinary.md", "ordinary").isSuccess());
        assertTrue(fs.write(CTX, "docs/private/mounted.md", "mounted").isSuccess());

        assertFalse(fs.delete(CTX, path).isSuccess());
        assertTrue(fs.exists(CTX, "docs/ordinary.md"));
        assertTrue(fs.exists(CTX, "docs/private/mounted.md"));
    }

    @Test
    void remoteDeletePreservesLiteralDotSegments() {
        var ordinary = new RemoteFilesystem(new InMemoryStore(), List.of("ordinary"));
        var mounted = new RemoteFilesystem(new InMemoryStore(), List.of("mounted"));
        var fs = new CompositeFilesystem(ordinary, Map.of("docs/private/", mounted));
        assertTrue(fs.write(CTX, "docs/./private/a.md", "literal").isSuccess());
        assertTrue(fs.write(CTX, "docs/private/a.md", "mounted").isSuccess());

        assertTrue(fs.delete(CTX, "docs/./private/a.md").isSuccess());
        assertFalse(fs.exists(CTX, "docs/./private/a.md"));
        assertTrue(fs.exists(CTX, "docs/private/a.md"));
    }

    @ParameterizedTest
    @CsvSource({
        "move source, docs/section/private/",
        "move destination, docs/section/private/",
        "delete, docs/section/private/",
        "move source, docs//section/private/",
        "move destination, docs//section/private/",
        "delete, docs//section/private/"
    })
    void normalizedRemoteMutationRejectsAliasOfDirectoryWithNestedMount(
            String operation, String childMount) throws Exception {
        var parent = backend("normalized", "parent");
        var child = backend("remote", "child");
        var fs =
                new CompositeFilesystem(
                        backend("remote", "default"), Map.of("docs/", parent, childMount, child));
        String mountedFile = childMount + "mounted.md";
        assertTrue(fs.write(CTX, "docs/section/ordinary.md", "ordinary").isSuccess());
        assertTrue(fs.write(CTX, mountedFile, "mounted").isSuccess());
        assertTrue(fs.write(CTX, "docs/archive/source.md", "source").isSuccess());
        var result =
                switch (operation) {
                    case "move source" -> fs.move(CTX, "docs//section", "docs/archive");
                    case "move destination" -> fs.move(CTX, "docs/archive", "docs//section");
                    case "delete" -> fs.delete(CTX, "docs//section");
                    default -> throw new AssertionError(operation);
                };

        assertFalse(result.isSuccess());
        assertTrue(fs.exists(CTX, "docs/section/ordinary.md"));
        assertTrue(fs.exists(CTX, mountedFile));
        assertTrue(fs.exists(CTX, "docs/archive/source.md"));
        assertFalse(fs.exists(CTX, "docs/archive/ordinary.md"));
        assertFalse(fs.exists(CTX, "docs/section/source.md"));
    }

    @Test
    void verbatimMountedRemoteMutatesDoubleSlashKeyWithoutTouchingNestedMount() throws Exception {
        var parent = backend("remote", "parent");
        var fs =
                new CompositeFilesystem(
                        backend("remote", "default"),
                        Map.of(
                                "docs/",
                                parent,
                                "docs/section/private/",
                                backend("remote", "child")));
        assertTrue(fs.write(CTX, "docs//section/alias.md", "literal key").isSuccess());
        assertTrue(fs.write(CTX, "docs/section/private/mounted.md", "mounted").isSuccess());

        assertTrue(fs.move(CTX, "docs//section", "docs/archive").isSuccess());
        assertFalse(parent.exists(CTX, "//section/alias.md"));
        assertTrue(fs.exists(CTX, "docs/archive/alias.md"));
        assertTrue(fs.move(CTX, "docs/archive", "docs//section").isSuccess());
        assertTrue(parent.exists(CTX, "//section/alias.md"));
        assertTrue(fs.delete(CTX, "docs//section").isSuccess());
        assertFalse(parent.exists(CTX, "//section/alias.md"));
        assertTrue(fs.exists(CTX, "docs/section/private/mounted.md"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"remote", "normalized"})
    void mountedRemoteRootIsAPointForDeleteAndMoveSourceButNotMoveDestination(String kind)
            throws Exception {
        var parent = backend(kind, "parent");
        var fs =
                new CompositeFilesystem(
                        backend("remote", "default"),
                        Map.of("docs/", parent, "docs/private/", backend("remote", "child")));
        assertTrue(parent.write(CTX, "/", "root object").isSuccess());
        assertTrue(parent.write(CTX, "/ordinary.md", "ordinary").isSuccess());
        assertTrue(fs.write(CTX, "docs/private/mounted.md", "mounted").isSuccess());
        assertTrue(fs.write(CTX, "docs/archive/private/source.md", "source").isSuccess());

        assertFalse(fs.move(CTX, "docs/archive", "docs//").isSuccess());
        assertTrue(fs.exists(CTX, "docs/archive/private/source.md"));
        assertFalse(parent.exists(CTX, "/private/source.md"));
        assertTrue(fs.move(CTX, "docs//", "docs/moved.md").isSuccess());
        assertEquals("root object", fs.read(CTX, "docs/moved.md", 0, 0).fileData().content());
        assertFalse(parent.read(CTX, "/", 0, 0).isSuccess());
        assertTrue(parent.write(CTX, "/", "root object").isSuccess());
        assertTrue(fs.delete(CTX, "docs//").isSuccess());
        assertFalse(parent.read(CTX, "/", 0, 0).isSuccess());
        assertTrue(parent.exists(CTX, "/ordinary.md"));
        assertTrue(fs.exists(CTX, "docs/private/mounted.md"));
    }

    @ParameterizedTest
    @CsvSource({"remote, .", "remote, /", "normalized, .", "normalized, /"})
    void defaultRemoteRejectsMoveIntoRootWithNestedMount(String kind, String destination)
            throws Exception {
        var primary = backend(kind, "primary");
        var mounted = backend("remote", "mounted");
        var fs = new CompositeFilesystem(primary, Map.of("docs/", mounted));
        assertTrue(primary.write(CTX, "/docs/note.md", "before").isSuccess());
        assertTrue(fs.write(CTX, "/src/docs/note.md", "after").isSuccess());

        var result = fs.move(CTX, "/src", destination);

        assertFalse(result.isSuccess());
        assertEquals("after", fs.read(CTX, "/src/docs/note.md", 0, 0).fileData().content());
        assertEquals("before", primary.read(CTX, "/docs/note.md", 0, 0).fileData().content());
        assertFalse(fs.exists(CTX, "/docs/note.md"));
    }

    @Test
    void mutationChecksDriveAliasAfterStrippingParentMount() throws Exception {
        var ordinary = backend("local", "ordinary");
        var parent = backend("local", "parent");
        var child = backend("remote", "child");
        var fs =
                new CompositeFilesystem(
                        ordinary, Map.of("docs/", parent, "docs/section/private/", child));
        assertTrue(fs.write(CTX, "docs/section/ordinary.md", "ordinary").isSuccess());
        assertTrue(fs.write(CTX, "docs/section/private/mounted.md", "mounted").isSuccess());

        assertFalse(fs.move(CTX, "docs/C:/section", "docs/archive").isSuccess());
        assertFalse(fs.delete(CTX, "docs/C:/section").isSuccess());
        assertTrue(fs.exists(CTX, "docs/section/ordinary.md"));
        assertTrue(fs.exists(CTX, "docs/section/private/mounted.md"));
    }

    @Test
    void overlayGlobDoesNotListLowerFileShadowedByLocalDirectory() throws Exception {
        var upper = backend("local", "upper");
        var lower = backend("remote", "lower");
        var overlay = new OverlayFilesystem(upper, lower);
        assertTrue(upper.write(CTX, "/guide.md/index.txt", "upper directory").isSuccess());
        assertTrue(lower.write(CTX, "/guide.md", "lower file").isSuccess());
        assertTrue(lower.write(CTX, "/visible.md", "visible").isSuccess());

        assertFalse(overlay.read(CTX, "/guide.md", 0, 10).isSuccess());
        assertTrue(overlay.read(CTX, "/visible.md", 0, 10).isSuccess());
        assertEquals(
                List.of("/visible.md"),
                overlay.glob(CTX, "*.md", "/").matches().stream().map(FileInfo::path).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/docs/"})
    void overlayGlobUsesTheUpperKeyScanForShadowing(String directory) {
        var store = spy(new InMemoryStore());
        var upper = new RemoteFilesystem(store);
        var lower = new RemoteFilesystem(new InMemoryStore());
        var overlay = new OverlayFilesystem(upper, lower);
        String shadowed = directory + "guide.md";
        String shared = directory + "shared.md";
        String visible = directory + "guide.md-other.md";
        assertTrue(upper.write(CTX, shadowed + "/index.txt", "upper directory").isSuccess());
        assertTrue(upper.write(CTX, shared, "upper file").isSuccess());
        assertTrue(lower.write(CTX, shadowed, "lower file").isSuccess());
        assertTrue(lower.write(CTX, shared, "lower copy").isSuccess());
        assertTrue(lower.write(CTX, visible, "visible").isSuccess());

        upper.glob(CTX, "*.md", directory);
        long baselineListCalls = listCalls(store);
        var result = overlay.glob(CTX, "*.md", directory);
        assertTrue(result.isSuccess(), result::error);
        assertEquals(baselineListCalls, listCalls(store) - baselineListCalls);
        assertEquals(
                List.of(visible, shared), result.matches().stream().map(FileInfo::path).toList());
        assertFalse(overlay.read(CTX, shadowed, 0, 10).isSuccess());
        assertEquals("visible", overlay.read(CTX, visible, 0, 10).fileData().content());
        assertEquals("upper file", overlay.read(CTX, shared, 0, 10).fileData().content());
        assertTrue(
                overlay.ls(CTX, directory).entries().stream()
                        .anyMatch(
                                entry ->
                                        entry.isDirectory()
                                                && entry.path().equals(shadowed + "/")));
    }

    private static long listCalls(InMemoryStore store) {
        return mockingDetails(store).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("listKeys"))
                .count();
    }

    @Test
    void overlayGlobKeepsLegacyReplayReads() {
        var upper = mock(AbstractFilesystem.class);
        var lower = mock(AbstractFilesystem.class);
        var olderMatch = FileInfo.ofFile("/guide.md", 1, "");
        when(upper.requiresLegacyFilesystemReplay()).thenReturn(true);
        when(upper.glob(CTX, "*.md", "/")).thenReturn(GlobResult.success(List.of()));
        when(lower.glob(CTX, "*.md", "/")).thenReturn(GlobResult.success(List.of(olderMatch)));

        assertEquals(
                List.of(olderMatch),
                new OverlayFilesystem(upper, lower).glob(CTX, "*.md", "/").matches());
        verify(upper, never()).exists(any(), anyString());
    }

    @Test
    void overlayGlobKeepsLowerResultsWhenUpperSearchFails() {
        var upper = mock(AbstractFilesystem.class);
        var lower = mock(AbstractFilesystem.class);
        var lowerMatch = FileInfo.ofFile("/guide.md", 1, "");
        when(upper.glob(CTX, "*.md", "/")).thenReturn(GlobResult.fail("backend unavailable"));
        when(lower.glob(CTX, "*.md", "/")).thenReturn(GlobResult.success(List.of(lowerMatch)));

        var result = new OverlayFilesystem(upper, lower).glob(CTX, "*.md", "/");
        assertEquals(List.of(lowerMatch), result.matches());
        verify(upper, never()).exists(any(), anyString());
    }

    @Test
    void overlayMoveCannotCopyAShadowedTemplateThroughALocalAlias() throws Exception {
        var upper = backend("remote", "upper");
        var lower = backend("local", "template");
        var mounted = backend("remote", "mounted");
        var fs =
                new CompositeFilesystem(
                        new OverlayFilesystem(upper, lower), Map.of("docs/private/", mounted));
        assertTrue(lower.write(CTX, "docs/private/a.md", "template").isSuccess());
        assertTrue(fs.write(CTX, "docs/private/a.md", "mounted").isSuccess());

        assertFalse(fs.move(CTX, "docs/./private/a.md", "out.md").isSuccess());
        assertFalse(upper.exists(CTX, "out.md"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void longestPrefixWinsForAllRoutedCommands(String kind) throws Exception {
        var fallback = backend(kind, "default");
        var parent = backend(kind, "parent");
        var child = backend(kind, "child");
        var exact = backend(kind, "exact");
        var fs =
                new CompositeFilesystem(
                        fallback,
                        Map.of(
                                "scratch", parent,
                                "/scratch/deep/", child,
                                "scratch/deep/a.md", exact),
                        null,
                        Set.of("scratch"));
        assertTrue(fs.write(CTX, "/scratch/deep/a.md", "exact NEEDLE").isSuccess());
        assertTrue(fs.write(CTX, "scratch/deep/b.md", "child NEEDLE").isSuccess());
        assertTrue(fs.write(CTX, "scratch/c.md", "parent NEEDLE").isSuccess());
        assertTrue(fs.write(CTX, "scratchpad/d.md", "fallback NEEDLE").isSuccess());
        assertSame(exact, fs.filesystemFor("scratch/deep/a.md"));
        assertSame(child, fs.filesystemFor("/scratch/deep/b.md"));
        assertSame(parent, fs.filesystemFor("scratch/c.md"));
        assertSame(fallback, fs.filesystemFor("/scratchpad/d.md"));
        assertEquals("exact NEEDLE", fs.read(CTX, "scratch/deep/a.md", 0, 0).fileData().content());
        assertEquals("child NEEDLE", fs.read(CTX, "/scratch/deep/b.md", 0, 0).fileData().content());
        assertEquals(
                List.of("scratch/deep/a.md", "/scratch/deep/b.md"),
                fs.ls(CTX, "/scratch/deep/").entries().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of("scratch/deep/a.md", "/scratch/deep/b.md"),
                fs.glob(CTX, "*.md", "/scratch/deep/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        assertEquals(
                List.of("scratch/deep/a.md", "/scratch/deep/b.md"),
                fs.grep(CTX, "NEEDLE", "/scratch/deep/", null).matches().stream()
                        .map(GrepMatch::path)
                        .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AGENTS.md", "/AGENTS.md"})
    void exactRootFileDoesNotRemapOrSearchUnrelatedChildren(String prefix) {
        var fallback = new RemoteFilesystem(new InMemoryStore(), List.of("default"));
        var remote = new RemoteFilesystem(new InMemoryStore(), List.of("root"));
        var fs = new CompositeFilesystem(fallback, Map.of(prefix, remote));
        assertTrue(remote.write(CTX, "/AGENTS.md", "NEEDLE root").isSuccess());
        assertTrue(remote.write(CTX, "/other.md", "NEEDLE unrelated").isSuccess());
        assertSame(fallback, fs.filesystemFor("AGENTS.md/child.md"));
        assertSame(fallback, fs.filesystemFor("AGENTS.md.bak"));
        assertEquals(
                List.of(prefix), fs.ls(CTX, "/").entries().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of(prefix),
                fs.glob(CTX, "**/*.md", "/").matches().stream().map(FileInfo::path).toList());
        var grep = fs.grep(CTX, "NEEDLE", "/", null);
        assertEquals(List.of(prefix), grep.matches().stream().map(GrepMatch::path).toList());
        assertEquals(
                "NEEDLE root",
                fs.read(CTX, grep.matches().get(0).path(), 0, 0).fileData().content());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "."})
    void rootLsPropagatesDefaultFailure(String path) {
        var fallback = mock(AbstractFilesystem.class);
        when(fallback.ls(CTX, "/")).thenReturn(LsResult.fail("default unavailable"));
        var fs = new CompositeFilesystem(fallback, Map.of());
        var result = fs.ls(CTX, path);
        assertFalse(result.isSuccess());
        assertEquals("default unavailable", result.error());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "."})
    @org.junit.jupiter.params.provider.NullSource
    void rootGlobPropagatesDefaultFailure(String path) {
        var fallback = mock(AbstractFilesystem.class);
        when(fallback.glob(CTX, "**/*.md", path))
                .thenReturn(GlobResult.fail("default unavailable"));
        var fs = new CompositeFilesystem(fallback, Map.of());
        var result = fs.glob(CTX, "**/*.md", path);
        assertFalse(result.isSuccess());
        assertEquals("default unavailable", result.error());
    }

    @Test
    void rootGlobPropagatesRelevantRouteFailure() {
        var fallback = new RemoteFilesystem(new InMemoryStore(), List.of("default"));
        var route = mock(AbstractFilesystem.class);
        when(route.glob(CTX, "**/*.md", "/")).thenReturn(GlobResult.fail("route unavailable"));
        var fs = new CompositeFilesystem(fallback, Map.of("memory/", route));
        var result = fs.glob(CTX, "**/*.md", "/");
        assertFalse(result.isSuccess());
        assertEquals("route unavailable", result.error());
    }

    @Test
    void scopedGlobFindsImplicitRecursiveMatchesInsideADescendantMount() {
        var fallback = new RemoteFilesystem(new InMemoryStore(), List.of("default"));
        var route = new RemoteFilesystem(new InMemoryStore(), List.of("mounted"));
        var fs = new CompositeFilesystem(fallback, Map.of("docs/mounted/", route));
        assertTrue(fs.write(CTX, "docs/mounted/nested/notes/a.md", "a").isSuccess());
        var result = fs.glob(CTX, "notes/*.md", "/docs");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(
                List.of("docs/mounted/nested/notes/a.md"),
                result.matches().stream().map(FileInfo::path).toList());
    }

    @Test
    void scopedGlobMatchesAGlobstarSpanningTheMountBoundary() {
        var fallback = new RemoteFilesystem(new InMemoryStore());
        var mount = new RemoteFilesystem(new InMemoryStore());
        var fs = new CompositeFilesystem(fallback, Map.of("docs/notes/", mount));
        assertTrue(fs.write(CTX, "docs/notes/report.md", "a").isSuccess());

        assertEquals(
                List.of("docs/notes/report.md"),
                fs.glob(CTX, "**/notes**.md", "/docs").matches().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @Test
    void rootGlobKeepsBraceAlternativesAfterRemappingAnOverlappingLiteralMount() {
        var fallback = new RemoteFilesystem(new InMemoryStore());
        var mount = new RemoteFilesystem(new InMemoryStore());
        var fs = new CompositeFilesystem(fallback, Map.of("{alpha/", mount));
        assertTrue(fs.write(CTX, "{alpha/gamma/report.md", "a").isSuccess());

        assertEquals(
                List.of("{alpha/gamma/report.md"),
                fs.glob(CTX, "**/{alpha/beta,gamma}/report.md", "/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @Test
    void rootGlobCanUseABasenameOnlyMountedBackend() {
        var fallback = new RemoteFilesystem(new InMemoryStore());
        var mount = mock(AbstractFilesystem.class);
        when(mount.glob(eq(CTX), anyString(), eq("/")))
                .thenAnswer(
                        call ->
                                List.of("*.md", "**/*").contains(call.getArgument(1))
                                        ? GlobResult.success(
                                                List.of(
                                                        FileInfo.ofFile("/notes/a.md", 1L, ""),
                                                        FileInfo.ofFile("/other/b.md", 1L, "")))
                                        : GlobResult.success(List.of()));
        var fs = new CompositeFilesystem(fallback, Map.of("memory/", mount));

        assertEquals(
                List.of("memory/notes/a.md"),
                fs.glob(CTX, "**/notes/*.md", "/").matches().stream().map(FileInfo::path).toList());
    }

    @Test
    void legacyReplayKeepsExactRouteChildRoutingAndGrepCalls() {
        var fallback = mock(AbstractFilesystem.class);
        var legacy = mock(AbstractFilesystem.class);
        when(legacy.requiresLegacyFilesystemReplay()).thenReturn(true);
        when(fallback.grep(CTX, "NEEDLE", "/", null)).thenReturn(GrepResult.success(List.of()));
        when(legacy.exists(CTX, "/AGENTS.md")).thenReturn(true);
        when(legacy.grep(CTX, "NEEDLE", "/AGENTS.md", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("/AGENTS.md", 1, "NEEDLE"))));
        var fs = new CompositeFilesystem(fallback, Map.of("AGENTS.md", legacy));
        assertTrue(fs.requiresLegacyFilesystemReplay());
        assertSame(legacy, fs.filesystemFor("AGENTS.md/child.md"));
        fs.read(CTX, "AGENTS.md/child.md", 0, 0);
        verify(legacy).read(CTX, "/child.md", 0, 0);
        assertEquals(
                List.of("AGENTS.md"),
                fs.grep(CTX, "NEEDLE", "/", null).matches().stream().map(GrepMatch::path).toList());
        verify(legacy).grep(CTX, "NEEDLE", "/AGENTS.md", null);
    }

    private CompositeFilesystem legacyPrefix(
            AbstractFilesystem fallback, AbstractFilesystem routed) {
        when(fallback.requiresLegacyFilesystemReplay()).thenReturn(true);
        when(fallback.ls(CTX, "/")).thenReturn(LsResult.success(List.of()));
        when(fallback.glob(CTX, "**/*", "/")).thenReturn(GlobResult.success(List.of()));
        when(fallback.grep(CTX, "NEEDLE", "/", null)).thenReturn(GrepResult.success(List.of()));
        when(routed.exists(CTX, "/scratch")).thenReturn(true);
        when(routed.glob(CTX, "**/*", "/")).thenReturn(GlobResult.success(List.of()));
        when(routed.grep(CTX, "NEEDLE", "/", null)).thenReturn(GrepResult.success(List.of()));
        return new CompositeFilesystem(
                fallback, Map.of("scratch", routed), null, Set.of("scratch"));
    }

    @Test
    void legacyExplicitPrefixRootLsStillChecksTheExactFile() {
        var routed = mock(AbstractFilesystem.class);
        var fs = legacyPrefix(mock(AbstractFilesystem.class), routed);
        var result = fs.ls(CTX, "/");
        assertEquals(List.of(FileInfo.ofFile("scratch", 0L, "")), result.entries());
        verify(routed).exists(CTX, "/scratch");
        verify(routed, never()).ls(CTX, "/");
    }

    @Test
    void legacyExplicitPrefixRootGlobStillChecksTheExactFile() {
        var routed = mock(AbstractFilesystem.class);
        var fs = legacyPrefix(mock(AbstractFilesystem.class), routed);
        var result = fs.glob(CTX, "**/*", "/");
        assertEquals(List.of(FileInfo.ofFile("scratch", 0L, "")), result.matches());
        verify(routed).exists(CTX, "/scratch");
        verify(routed, never()).glob(any(), anyString(), anyString());
    }

    @Test
    void legacyExplicitPrefixRootGrepStillUsesTheRawExactPath() {
        var routed = mock(AbstractFilesystem.class);
        var fs = legacyPrefix(mock(AbstractFilesystem.class), routed);
        when(routed.grep(CTX, "NEEDLE", "/scratch", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("/scratch", 1, "NEEDLE"))));
        assertEquals(
                List.of(new GrepMatch("scratch", 1, "NEEDLE")),
                fs.grep(CTX, "NEEDLE", "/", null).matches());
        verify(routed).exists(CTX, "/scratch");
        verify(routed, never()).grep(CTX, "NEEDLE", "/", null);
    }

    @Test
    void legacyExplicitPrefixScopedResultsKeepHistoricalRemapping() {
        var routed = mock(AbstractFilesystem.class);
        var fs = legacyPrefix(mock(AbstractFilesystem.class), routed);
        when(routed.ls(CTX, "/sub"))
                .thenReturn(LsResult.success(List.of(FileInfo.ofFile("/a.md", 1L, ""))));
        when(routed.glob(CTX, "*.md", "/sub"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("/a.md", 1L, ""))));
        when(routed.grep(CTX, "NEEDLE", "/sub", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("/a.md", 1, "NEEDLE"))));
        assertEquals(
                List.of("scratch"),
                fs.ls(CTX, "scratch/sub").entries().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of("scratch"),
                fs.glob(CTX, "*.md", "scratch/sub").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        assertEquals(
                List.of("scratch"),
                fs.grep(CTX, "NEEDLE", "scratch/sub", null).matches().stream()
                        .map(GrepMatch::path)
                        .toList());
    }

    @Test
    void legacyLeadingSlashPrefixKeepsTheHistoricalRawExactPath() {
        var fallback = mock(AbstractFilesystem.class);
        var routed = mock(AbstractFilesystem.class);
        when(routed.requiresLegacyFilesystemReplay()).thenReturn(true);
        when(fallback.ls(CTX, "/")).thenReturn(LsResult.success(List.of()));
        when(fallback.grep(CTX, "NEEDLE", "/", null)).thenReturn(GrepResult.success(List.of()));
        when(routed.exists(CTX, "//scratch")).thenReturn(true);
        when(routed.grep(CTX, "NEEDLE", "//scratch", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("//scratch", 1, "NEEDLE"))));
        var fs =
                new CompositeFilesystem(
                        fallback, Map.of("/scratch", routed), null, Set.of("/scratch"));
        assertEquals(List.of(FileInfo.ofFile("/scratch", 0L, "")), fs.ls(CTX, "/").entries());
        assertEquals(
                List.of(new GrepMatch("/scratch", 1, "NEEDLE")),
                fs.grep(CTX, "NEEDLE", "/", null).matches());
        verify(routed).grep(CTX, "NEEDLE", "//scratch", null);
        verify(routed, never()).grep(CTX, "NEEDLE", "/", null);
        fs.read(CTX, "scratch/sub", 0, 0);
        verify(routed).read(CTX, "/sub", 0, 0);
    }

    private CompositeFilesystem shadowedRoutes(String kind) throws Exception {
        var fallback = backend(kind, "default");
        var parent = backend(kind, "parent");
        var child = backend(kind, "child");
        var exact = backend(kind, "exact");
        var fs =
                new CompositeFilesystem(
                        fallback,
                        Map.of(
                                "scratch/", parent,
                                "scratch/deep/", child,
                                "scratch/deep/a.md", exact));
        assertTrue(fallback.write(CTX, "/scratch/deep/default.md", "HIDDEN default").isSuccess());
        assertTrue(parent.write(CTX, "/deep/parent.md", "HIDDEN parent").isSuccess());
        assertTrue(child.write(CTX, "/a.md", "HIDDEN child").isSuccess());
        assertTrue(fs.write(CTX, "scratch/deep/a.md", "visible a").isSuccess());
        assertTrue(fs.write(CTX, "scratch/deep/b.md", "visible b").isSuccess());
        return fs;
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void rootGlobOnlyReturnsFilesOwnedByTheLongestRoute(String kind) throws Exception {
        var fs = shadowedRoutes(kind);
        var result = fs.glob(CTX, "**/*.md", "/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(
                List.of("scratch/deep/a.md", "scratch/deep/b.md"),
                result.matches().stream().map(FileInfo::path).toList());
        for (var file : result.matches()) {
            assertTrue(fs.read(CTX, file.path(), 0, 0).isSuccess(), file.path());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void rootGrepOnlyReturnsFilesOwnedByTheLongestRoute(String kind) throws Exception {
        var fs = shadowedRoutes(kind);
        assertEquals(List.of(), fs.grep(CTX, "HIDDEN", "/", null).matches());
        var result = fs.grep(CTX, "visible", "/", null);
        assertTrue(result.isSuccess(), result.error());
        assertEquals(2, result.matches().size());
        for (var match : result.matches()) {
            assertEquals(match.text(), fs.read(CTX, match.path(), 0, 0).fileData().content());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void scopedGlobFiltersShadowedFilesAndIncludesDescendantRoutes(String kind) throws Exception {
        var fs = shadowedRoutes(kind);
        for (String scope : List.of("scratch/", "/scratch/deep/")) {
            var result = fs.glob(CTX, "*.md", scope);
            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    List.of("scratch/deep/a.md", "scratch/deep/b.md"),
                    result.matches().stream().map(FileInfo::path).sorted().toList(),
                    scope);
            for (var file : result.matches()) {
                assertTrue(fs.read(CTX, file.path(), 0, 0).isSuccess(), file.path());
            }
        }
        assertEquals(
                List.of("scratch/deep/a.md"),
                fs.glob(CTX, "deep/a*.md", "scratch/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        for (String pattern : List.of("deep/*.md", "de*/*.md", "{deep,other}/*.md")) {
            assertEquals(
                    List.of("scratch/deep/a.md", "scratch/deep/b.md"),
                    fs.glob(CTX, pattern, "scratch/").matches().stream()
                            .map(FileInfo::path)
                            .toList(),
                    pattern);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void scopedGrepFiltersShadowedFilesAndIncludesDescendantRoutes(String kind) throws Exception {
        var fs = shadowedRoutes(kind);
        for (String scope : List.of("scratch/", "/scratch/deep/")) {
            assertEquals(List.of(), fs.grep(CTX, "HIDDEN", scope, null).matches(), scope);
            var result = fs.grep(CTX, "visible", scope, "*.md");
            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    List.of("scratch/deep/a.md", "scratch/deep/b.md"),
                    result.matches().stream().map(GrepMatch::path).sorted().toList(),
                    scope);
            for (var match : result.matches()) {
                assertEquals(match.text(), fs.read(CTX, match.path(), 0, 0).fileData().content());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void scopedLsExposesChildMountsAndExactFilesWithoutStaleEntries(String kind) throws Exception {
        var fs = shadowedRoutes(kind);
        assertEquals(
                List.of("scratch/deep/"),
                fs.ls(CTX, "scratch/").entries().stream().map(FileInfo::path).toList());
        var result = fs.ls(CTX, "/scratch/deep/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(
                List.of("scratch/deep/a.md", "scratch/deep/b.md"),
                result.entries().stream().map(FileInfo::path).sorted().toList());
        for (var file : result.entries()) {
            assertEquals(
                    file.path().endsWith("a.md") ? "visible a" : "visible b",
                    fs.read(CTX, file.path(), 0, 0).fileData().content());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void scopedSearchDoesNotExposeAnEmptyChildMountsStaleParentFile(String kind) throws Exception {
        var parent = backend(kind, "parent");
        var fs =
                new CompositeFilesystem(
                        backend(kind, "default"),
                        Map.of("scratch/", parent, "scratch/deep/", backend(kind, "child")));
        assertTrue(parent.write(CTX, "/deep/stale.md", "STALE").isSuccess());
        assertEquals(List.of(), fs.glob(CTX, "*.md", "scratch/").matches());
        assertEquals(List.of(), fs.grep(CTX, "STALE", "scratch/", null).matches());
        assertFalse(fs.read(CTX, "scratch/deep/stale.md", 0, 0).isSuccess());
    }

    @Test
    void scopedSearchQueriesOnlyTheRequestedSubtreeAndItsDescendantMounts() {
        var parent = mock(AbstractFilesystem.class);
        var child = mock(AbstractFilesystem.class);
        var unrelated = mock(AbstractFilesystem.class);
        var fallback = mock(AbstractFilesystem.class);
        when(parent.glob(CTX, "*.md", "/sub")).thenReturn(GlobResult.success(List.of()));
        when(parent.grep(CTX, "NEEDLE", "/sub", null)).thenReturn(GrepResult.success(List.of()));
        when(child.glob(CTX, "*.md", "/"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("/a.md", 1L, ""))));
        when(child.grep(CTX, "NEEDLE", "/", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("/a.md", 1, "NEEDLE"))));
        var fs =
                new CompositeFilesystem(
                        fallback,
                        Map.of(
                                "scratch/", parent,
                                "scratch/sub/deep/", child,
                                "scratch/other/", unrelated));
        assertEquals(
                List.of("scratch/sub/deep/a.md"),
                fs.glob(CTX, "*.md", "scratch/sub").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        assertEquals(
                List.of("scratch/sub/deep/a.md"),
                fs.grep(CTX, "NEEDLE", "scratch/sub", null).matches().stream()
                        .map(GrepMatch::path)
                        .toList());
        verify(parent, never()).glob(CTX, "*.md", "/");
        verify(parent, never()).grep(CTX, "NEEDLE", "/", null);
        verify(unrelated, never()).glob(any(), anyString(), anyString());
        verify(unrelated, never()).grep(any(), anyString(), any(), any());
        verify(fallback, never()).glob(any(), anyString(), anyString());
        verify(fallback, never()).grep(any(), anyString(), any(), any());
    }

    @Test
    void scopedSearchPropagatesDescendantRouteFailures() {
        var parent = new RemoteFilesystem(new InMemoryStore(), List.of("parent"));
        var child = mock(AbstractFilesystem.class);
        when(child.glob(CTX, "*.md", "/")).thenReturn(GlobResult.fail("child glob unavailable"));
        when(child.grep(CTX, "NEEDLE", "/", null))
                .thenReturn(GrepResult.fail("child grep unavailable"));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of("scratch/", parent, "scratch/deep/", child));
        assertEquals("child glob unavailable", fs.glob(CTX, "*.md", "scratch/").error());
        assertEquals("child grep unavailable", fs.grep(CTX, "NEEDLE", "scratch/", null).error());
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void scopedDefaultSearchIncludesOnlyVisibleFilesAndNestedMounts(String kind) throws Exception {
        var fallback = backend(kind, "default");
        var fs = new CompositeFilesystem(fallback, Map.of("scratch/deep/", backend(kind, "child")));
        assertTrue(fallback.write(CTX, "/scratch/deep/stale.md", "HIDDEN").isSuccess());
        assertTrue(fs.write(CTX, "scratch/a.md", "visible a").isSuccess());
        assertTrue(fs.write(CTX, "scratch/deep/b.md", "visible b").isSuccess());
        assertTrue(fs.write(CTX, "scratchpad/c.md", "visible outside").isSuccess());
        assertEquals(
                List.of("scratch/a.md", "scratch/deep/b.md"),
                fs.glob(CTX, "*.md", "scratch/").matches().stream()
                        .map(file -> file.path().replaceFirst("^/", ""))
                        .sorted()
                        .toList());
        assertEquals(List.of(), fs.grep(CTX, "HIDDEN", "scratch/", null).matches());
        assertEquals(
                List.of("scratch/a.md", "scratch/deep/b.md"),
                fs.grep(CTX, "visible", "scratch/", null).matches().stream()
                        .map(match -> match.path().replaceFirst("^/", ""))
                        .sorted()
                        .toList());
    }

    @Test
    void scopedSearchChecksLogicalRoutesEvenWhenTheyShareABackend() {
        var shared = new RemoteFilesystem(new InMemoryStore(), List.of("shared"));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of("scratch/", shared, "scratch/deep/", shared));
        assertTrue(shared.write(CTX, "/deep/a.md", "NEEDLE").isSuccess());
        for (String scope : List.of("scratch/", "/scratch/deep/")) {
            assertEquals(
                    List.of("scratch/deep/deep/a.md"),
                    fs.glob(CTX, "*.md", scope).matches().stream().map(FileInfo::path).toList());
            assertEquals(
                    List.of("scratch/deep/deep/a.md"),
                    fs.grep(CTX, "NEEDLE", scope, null).matches().stream()
                            .map(GrepMatch::path)
                            .toList());
        }
    }

    @Test
    void scopedGlobDoesNotQueryMountsOutsideTheRequestedPath() {
        var parent = new RemoteFilesystem(new InMemoryStore(), List.of("parent"));
        var relevant = new RemoteFilesystem(new InMemoryStore(), List.of("deep"));
        var unrelated = mock(AbstractFilesystem.class);
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of(
                                "scratch/", parent,
                                "scratch/deep/", relevant,
                                "scratch/other/", unrelated));
        assertTrue(fs.write(CTX, "scratch/deep/a.md", "a").isSuccess());
        assertEquals(
                List.of("scratch/deep/a.md"),
                fs.glob(CTX, "*.md", "scratch/deep/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        verify(unrelated, never()).glob(any(), anyString(), anyString());
    }

    @Test
    void rootGlobChecksLogicalRoutesEvenWhenTheyShareABackend() {
        var shared = new RemoteFilesystem(new InMemoryStore(), List.of("shared"));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of("scratch/", shared, "scratch/deep/", shared));
        assertTrue(shared.write(CTX, "/deep/a.md", "a").isSuccess());
        var result = fs.glob(CTX, "**/*.md", "/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(
                List.of("scratch/deep/deep/a.md"),
                result.matches().stream().map(FileInfo::path).toList());
        assertEquals("a", fs.read(CTX, result.matches().get(0).path(), 0, 0).fileData().content());
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void rootGlobWildcardDirectoriesIncludeMountLocalFiles(String kind) throws Exception {
        var fs =
                new CompositeFilesystem(
                        backend(kind, "default"), Map.of("notes/", backend(kind, "notes")));
        assertTrue(fs.write(CTX, "notes/a.md", "a").isSuccess());
        assertTrue(fs.write(CTX, "notes/nested/b.md", "b").isSuccess());
        for (String pattern : List.of("**/notes/*.md", "not*/*.md", "{notes,memory}/*.md")) {
            var result = fs.glob(CTX, pattern, "/");
            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    List.of("notes/a.md"),
                    result.matches().stream().map(FileInfo::path).toList(),
                    pattern);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void prefixMutationsAndTransfersKeepWorking(String kind) throws Exception {
        var fs = seededPrefix("scratch", kind);
        var append = fs.appendText(CTX, "/scratch/a.md", " appended");
        if ("local".equals(kind)) {
            assertEquals("Atomic text append is not supported", append.error());
        } else {
            assertTrue(append.isSuccess(), append.error());
        }
        assertTrue(fs.edit(CTX, "scratch/a.md", "NEEDLE", "EDITED", false).isSuccess());
        assertEquals(
                "local".equals(kind) ? "EDITED a" : "EDITED a appended",
                fs.read(CTX, "/scratch/a.md", 0, 0).fileData().content());
        assertTrue(fs.exists(CTX, "scratch/a.md"));
        assertEquals(
                "scratch/c.md",
                fs.move(CTX, "scratch/a.md", "/scratch/c.md").path().replaceFirst("^/", ""));
        assertFalse(fs.exists(CTX, "scratch/a.md"));
        assertTrue(fs.delete(CTX, "/scratch/c.md").isSuccess());
        assertFalse(fs.exists(CTX, "scratch/c.md"));
        var files =
                List.of(
                        Map.entry(
                                "/scratch/transfer.md", "bytes".getBytes(StandardCharsets.UTF_8)));
        var uploaded = fs.uploadFiles(CTX, files);
        assertTrue(uploaded.get(0).isSuccess());
        assertEquals("/scratch/transfer.md", uploaded.get(0).path());
        var downloaded = fs.downloadFiles(CTX, List.of("/scratch/transfer.md", "scratch/b.md"));
        assertEquals(
                List.of("/scratch/transfer.md", "scratch/b.md"),
                downloaded.stream().map(file -> file.path()).toList());
        assertArrayEquals(files.get(0).getValue(), downloaded.get(0).content());
        assertArrayEquals("NEEDLE b".getBytes(StandardCharsets.UTF_8), downloaded.get(1).content());
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void rootLsDoesNotDuplicateShadowedExactFiles(String kind) throws Exception {
        var fallback = backend(kind, "default");
        var exact = backend(kind, "exact");
        assertTrue(fallback.write(CTX, "/AGENTS.md", "hidden").isSuccess());
        assertTrue(exact.write(CTX, "/AGENTS.md", "visible").isSuccess());
        var fs = new CompositeFilesystem(fallback, Map.of("AGENTS.md", exact));
        var result = fs.ls(CTX, "/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(List.of("AGENTS.md"), result.entries().stream().map(FileInfo::path).toList());
    }

    @Test
    void legacyReplayRetainsRootGlobCallsAndSuppressedFailures() {
        var fallback = mock(AbstractFilesystem.class);
        var legacy = mock(AbstractFilesystem.class);
        when(legacy.requiresLegacyFilesystemReplay()).thenReturn(true);
        when(fallback.glob(CTX, "notes/*.md", "/"))
                .thenReturn(GlobResult.fail("historical failure"));
        when(legacy.glob(CTX, "notes/*.md", "/")).thenReturn(GlobResult.fail("historical failure"));
        var fs = new CompositeFilesystem(fallback, Map.of("memory/", legacy));
        assertTrue(fs.glob(CTX, "notes/*.md", "/").isSuccess());
        var calls = inOrder(fallback, legacy);
        calls.verify(fallback).glob(CTX, "notes/*.md", "/");
        calls.verify(legacy).glob(CTX, "notes/*.md", "/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "remote", "normalized"})
    void explicitPrefixKeepsTheNamedFileAddress(String kind) throws Exception {
        var routed = backend(kind, "scratch");
        var fs =
                new CompositeFilesystem(
                        backend(kind, "default"),
                        Map.of("scratch", routed),
                        null,
                        Set.of("scratch"));
        assertTrue(fs.write(CTX, "scratch", "named file").isSuccess());
        assertSame(routed, fs.filesystemFor("/scratch"));
        assertEquals("named file", routed.read(CTX, "/scratch", 0, 0).fileData().content());
        assertEquals("named file", fs.read(CTX, "/scratch", 0, 0).fileData().content());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scratch", "scratch/"})
    void routedEnumerationPropagatesFailures(String prefix) {
        var routed = mock(AbstractFilesystem.class);
        when(routed.ls(CTX, "/")).thenReturn(LsResult.fail("ls unavailable"));
        when(routed.glob(CTX, "*.md", "/")).thenReturn(GlobResult.fail("glob unavailable"));
        when(routed.grep(CTX, "NEEDLE", "/", null)).thenReturn(GrepResult.fail("grep unavailable"));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of(prefix, routed),
                        null,
                        Set.of(prefix));
        assertEquals("ls unavailable", fs.ls(CTX, directory(prefix)).error());
        assertEquals("glob unavailable", fs.glob(CTX, "*.md", directory(prefix)).error());
        assertEquals("grep unavailable", fs.grep(CTX, "NEEDLE", directory(prefix), null).error());
    }

    @Test
    void rootLsExposesMountsWithoutEnumeratingTheirContents() {
        var routed = mock(AbstractFilesystem.class);
        when(routed.ls(CTX, "/")).thenReturn(LsResult.fail("route unavailable"));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore(), List.of("default")),
                        Map.of("scratch/", routed));
        assertEquals(
                List.of("scratch/"),
                fs.ls(CTX, "/").entries().stream().map(FileInfo::path).toList());
        verify(routed, never()).ls(CTX, "/");
    }

    @Test
    void unrestrictedDefaultGlobKeepsReadableWorkspaceRelativePaths() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("workspace"));
        Path notes = Files.createDirectories(workspace.resolve("notes"));
        Files.writeString(notes.resolve("a.md"), "local file");
        var fs =
                new CompositeFilesystem(
                        new LocalFilesystem(workspace, false, 10, null),
                        Map.of(
                                "memory/",
                                new RemoteFilesystem(new InMemoryStore(), List.of("memory"))));
        var result = fs.glob(CTX, "notes/*.md", "/");
        assertTrue(result.isSuccess(), result.error());
        assertEquals(List.of("notes/a.md"), result.matches().stream().map(FileInfo::path).toList());
        assertEquals(
                "local file",
                fs.read(CTX, result.matches().get(0).path(), 0, 0).fileData().content());
    }
}
