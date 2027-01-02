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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Verifies glob behavior for local and remote filesystem implementations. */
class FilesystemGlobTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    @Test
    void hostGlobProbeWorksWithAnAsciiPathEncoding(@TempDir Path dir) throws Exception {
        try (var fs =
                FileSystems.newFileSystem(
                        dir.resolve("ascii.zip"),
                        Map.of("create", "true", "encoding", "US-ASCII"))) {
            assertThrows(IllegalArgumentException.class, () -> fs.getPath("e\u0301"));
            assertEquals(0, WorkspaceGlob.hostFlags(fs));
        }
    }

    @Test
    void mountedOverlaySearchKeepsBothLiteralRemoteFileNames() {
        var remote = new RemoteFilesystem(new InMemoryStore());
        var empty = new RemoteFilesystem(new InMemoryStore());
        var fs =
                new CompositeFilesystem(
                        empty, Map.of("docs/", new OverlayFilesystem(remote, empty)));
        var names = List.of("docs/team/notes.md", "docs/team\\notes.md");
        for (String name : names) {
            assertTrue(fs.write(RT, name, "needle: " + name).isSuccess());
        }
        assertEquals(
                names, fs.glob(RT, "*.md", "/").matches().stream().map(FileInfo::path).toList());
        var hits = fs.grep(RT, "needle", "/", "*.md").matches();
        assertEquals(
                Set.copyOf(names), hits.stream().map(GrepMatch::path).collect(Collectors.toSet()));
        for (var hit : hits) {
            assertEquals(
                    "needle: " + hit.path(), fs.read(RT, hit.path(), 0, 0).fileData().content());
            assertEquals("needle: " + hit.path(), hit.text());
        }
    }

    @Test
    void listingPreservesRemoteBackslashesInEitherLayer() {
        var remote = new RemoteFilesystem(new InMemoryStore());
        var empty = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "notes/child", "nested").isSuccess());
        assertTrue(remote.write(RT, "notes\\", "literal").isSuccess());
        var entries = remote.ls(RT, "/").entries();
        assertEquals(2, entries.size());
        for (var overlay :
                List.of(OverlayFilesystem.of(remote, empty), OverlayFilesystem.of(empty, remote))) {
            assertEquals(entries, overlay.ls(RT, "/").entries());
            var historical = mock(AbstractFilesystem.class);
            when(historical.requiresLegacyFilesystemReplay()).thenReturn(true);
            var routed = new CompositeFilesystem(overlay, Map.of("legacy/", historical));
            assertTrue(routed.ls(RT, "/").entries().containsAll(entries));
        }
    }

    @Test
    void overlayUsesCustomRemoteGrep() {
        var upper =
                new RemoteFilesystem(new InMemoryStore()) {
                    @Override
                    public GrepResult grep(
                            RuntimeContext rc, String pattern, String path, String glob) {
                        return super.grep(
                                rc, pattern.toLowerCase(java.util.Locale.ROOT), path, glob);
                    }
                };
        assertTrue(upper.write(RT, "guide.md", "ready").isSuccess());
        var overlay =
                OverlayFilesystem.of(
                        new BakedContextFilesystem(upper, RT),
                        new RemoteFilesystem(new InMemoryStore()));
        var expected = upper.grep(RT, "READY", "/", "*.md");
        assertEquals(1, expected.matches().size());
        assertEquals(expected, overlay.grep(RT, "READY", "/", "*.md"));
    }

    @Test
    void canonicalRemoteSpellingStillMergesWithNativeBackendAliases() {
        var upper = new RemoteFilesystem(new InMemoryStore());
        assertTrue(upper.write(RT, "team/notes.md", "remote").isSuccess());
        assertTrue(upper.write(RT, "team\\notes.md", "literal").isSuccess());
        var lower = mock(AbstractFilesystem.class);
        when(lower.globDetailed(RT, "*.md", "."))
                .thenReturn(
                        ListingResult.of(
                                GlobResult.success(
                                        List.of(FileInfo.ofFile("./team\\notes.md", 1, "")))));
        var fs = new OverlayFilesystem(upper, lower);
        assertEquals(
                List.of("/team/notes.md", "/team\\notes.md"),
                fs.glob(RT, "*.md", ".").matches().stream().map(FileInfo::path).sorted().toList());
    }

    @Test
    void indexedGrepShadowsDirectoriesAndSlashlessStoredKeysButNotSiblingPrefixes() {
        var store = new InMemoryStore();
        var upper = new RemoteFilesystem(store, List.of("upper"));
        store.put(List.of("upper"), "team/alias.md", Map.of("content", "changed"));
        assertTrue(upper.write(RT, "team/guide.md/index.txt", "index").isSuccess());
        var lower = new RemoteFilesystem(new InMemoryStore());
        for (String file :
                List.of("team/guide.md", "team/alias.md", "team/guid.md", "team/guides.md")) {
            assertTrue(lower.write(RT, file, "needle").isSuccess());
        }
        var hits = new OverlayFilesystem(upper, lower).grep(RT, "needle", "team", "*.md").matches();
        assertEquals(
                List.of("/team/guid.md", "/team/guides.md"),
                hits.stream().map(GrepMatch::path).sorted().toList());
    }

    @Test
    void upperRemoteHitNeverAsksHiddenProjectToParseItsPath() {
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "runbook:api.md", "upper").isSuccess());
        var project = mock(ProjectAwareOverlay.class);
        when(project.globDetailed(RT, "*.md", "/"))
                .thenReturn(ListingResult.of(GlobResult.success(List.of())));
        doThrow(new InvalidPathException("runbook:api.md", "not a Windows host path"))
                .when(project)
                .testGlobOrigin(any(), anyString(), any());
        var empty = new RemoteFilesystem(new InMemoryStore());
        var overlay = new OverlayFilesystem(remote, project);
        var fs = new CompositeFilesystem(empty, Map.of("docs/", overlay));
        assertEquals(
                List.of("docs/runbook:api.md"),
                fs.glob(RT, "*.md", "/").matches().stream().map(FileInfo::path).toList());
        assertTrue(overlay.testGlobOrigin(RT, "/runbook:api.md", leaf -> leaf == remote));
        verify(project, never()).testGlobOrigin(any(), anyString(), any());
    }

    @Test
    void localHitsUnderVirtualMountDoNotRequireAHostRepresentablePrefix(@TempDir Path dir)
            throws Exception {
        boolean windows = "\\".equals(dir.getFileSystem().getSeparator());
        String stored = windows ? "Guide.MD" : "caf\u00e9.md";
        String lookup =
                windows
                        ? "guide.md"
                        : System.getProperty("os.name").startsWith("Mac")
                                ? "cafe\u0301.md"
                                : stored;
        Files.writeString(dir.resolve(stored), "host");
        // NUL is also unrepresentable on Unix, so the same failure is observable off Windows.
        for (String mount : List.of("catalog:v2/", "virtual\0catalog/")) {
            var fs =
                    new CompositeFilesystem(
                            new RemoteFilesystem(new InMemoryStore()),
                            Map.of(mount, new LocalFilesystem(dir, true)));
            for (String pattern : List.of("*.md", mount + lookup)) {
                assertEquals(
                        List.of(mount + stored),
                        fs.glob(RT, pattern, "/").matches().stream().map(FileInfo::path).toList(),
                        pattern);
            }
        }
    }

    @Test
    void grepReusesOneRemoteListingForAllLowerFiles() {
        var store = spy(new InMemoryStore());
        var upper = new RemoteFilesystem(store);
        var lower = new RemoteFilesystem(new InMemoryStore());
        for (int i = 0; i < 100; i++) {
            assertTrue(lower.write(RT, "doc-" + i + ".md", "needle").isSuccess());
        }
        var fs = new OverlayFilesystem(new BakedContextFilesystem(upper, RT), lower);
        assertEquals(100, fs.grep(RT, "needle", "/", "*.md").matches().size());
        verify(store).listKeys(any(), anyString(), anyInt(), anyInt());
        verify(store, never()).get(any(), anyString());
    }

    @Test
    void grepOnlyReportsLinesFromTheReadableFile() {
        var upper = spy(new RemoteFilesystem(new InMemoryStore()));
        assertTrue(upper.write(RT, "/GUIDE.MD", "quota current").isSuccess());
        // Model a native, case-insensitive lower search without depending on rg or the OS.
        var lower = mock(LocalFilesystem.class);
        var lowerHits =
                List.of(
                        new GrepMatch("/GUIDE.MD", 1, "quota template"),
                        new GrepMatch("/GUIDE.MD", 2, "quota obsolete"),
                        new GrepMatch("/only.md", 1, "quota baseline"));
        when(lower.grepDetailed(RT, "quota", "/", "*.md"))
                .thenReturn(ListingResult.of(GrepResult.success(lowerHits)));
        var overlay = new OverlayFilesystem(upper, lower);

        assertEquals("quota current", overlay.read(RT, "/GUIDE.MD", 0, 0).fileData().content());
        clearInvocations(upper);
        assertEquals(List.of(lowerHits.get(2)), overlay.grep(RT, "quota", "/", "*.md").matches());
        verify(upper, never()).exists(RT, "/GUIDE.MD");
    }

    @Test
    void inheritedReplayGrepKeepsHistoricalMergeWithoutProbingUpper() {
        var upper = spy(new RemoteFilesystem(new InMemoryStore()));
        var lower = new RemoteFilesystem(new InMemoryStore());
        assertTrue(upper.write(RT, "guide.md", "updated").isSuccess());
        assertTrue(lower.write(RT, "guide.md", "quota").isSuccess());
        var overlay = new OverlayFilesystem(upper, lower);
        var historical = mock(AbstractFilesystem.class);
        when(historical.requiresLegacyFilesystemReplay()).thenReturn(true);
        var outer = new CompositeFilesystem(lower, Map.of("docs/", overlay, "old/", historical));
        assertEquals(1, outer.grep(RT, "quota", "docs", "*.md").matches().size());
        verify(upper).grep(RT, "quota", "/", "*.md");
        verify(upper, never()).grepWithListing(any(), anyString(), anyString(), anyString());
        verify(upper, never()).exists(RT, "/guide.md");
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.WINDOWS})
    void mountedLocalNamesKeepHostMatchingEvenThroughNestedViews(@TempDir Path dir)
            throws Exception {
        boolean windows = "\\".equals(dir.getFileSystem().getSeparator());
        String stored = windows ? "GUIDE.MD" : "caf\u00e9.md";
        String pattern = windows ? "guide.md" : "cafe\u0301.md";
        Files.writeString(dir.resolve(stored), "local");
        Files.writeString(dir.resolve("old-" + stored), "hidden");
        var local = new LocalFilesystem(dir, true);
        var overrides = new RemoteFilesystem(new InMemoryStore());
        assertTrue(overrides.write(RT, "old-" + stored, "override").isSuccess());
        var templates = new OverlayFilesystem(overrides, local);
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, stored, "remote").isSuccess());
        var empty = new RemoteFilesystem(new InMemoryStore());
        var inner = new CompositeFilesystem(empty, Map.of("host/", templates, "store/", remote));
        var outer =
                new CompositeFilesystem(
                        empty, Map.of("docs/team/", new BakedContextFilesystem(inner, RT)));
        assertEquals(1, local.glob(RT, pattern, "/").matches().size());
        assertTrue(remote.glob(RT, pattern, "/").matches().isEmpty());
        for (String scope : List.of("docs/team/host", "docs/team", "docs", "/")) {
            assertEquals(
                    List.of("docs/team/host/" + stored),
                    outer.glob(RT, "*" + pattern, scope).matches().stream()
                            .map(FileInfo::path)
                            .toList(),
                    scope);
        }
    }

    @Test
    void hostPatternSyntaxDoesNotInvalidateRemoteMountHits(@TempDir Path template) {
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "B.md", "remote").isSuccess());
        var mount = new OverlayFilesystem(remote, new LocalFilesystem(template, true));
        var fs =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("docs/", mount));

        assertEquals(
                List.of("docs/B.md"),
                fs.glob(RT, "docs/[A-\\Z].md", "/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @Test
    void wrappedSandboxUsesTheSameRootGlobFilterAndBoundContext() {
        var sandbox = mock(BaseSandboxFilesystem.class);
        var owner = RuntimeContext.builder().userId("catalog").build();
        String pattern = "[^A]*.md";
        when(sandbox.globDetailed(owner, pattern, "/"))
                .thenReturn(
                        ListingResult.of(
                                GlobResult.success(
                                        List.of(
                                                FileInfo.ofFile("README.md", 6, ""),
                                                FileInfo.ofFile("^guide.md", 1, "")))));
        var fs = new CompositeFilesystem(new BakedContextFilesystem(sandbox, owner), Map.of());
        assertEquals(
                List.of("^guide.md"),
                fs.glob(RT, pattern, "/").matches().stream().map(FileInfo::path).toList());
        verify(sandbox).globDetailed(owner, pattern, "/");
    }

    @Test
    void nestedScopedReplayKeepsHistoricalPatternAndExactMountCalls() {
        var empty = new RemoteFilesystem(new InMemoryStore());
        var exact = spy(new RemoteFilesystem(new InMemoryStore()));
        assertTrue(exact.write(RT, "team/README.md", "text").isSuccess());
        var subdir = spy(new RemoteFilesystem(new InMemoryStore()));
        var inner =
                new CompositeFilesystem(
                        empty, Map.of("team/README.md", exact, "team/sub/", subdir));
        var historical = mock(AbstractFilesystem.class);
        when(historical.requiresLegacyFilesystemReplay()).thenReturn(true);
        var outer = new CompositeFilesystem(empty, Map.of("docs/", inner, "old/", historical));
        assertEquals(
                List.of("docs/team/README.md"),
                outer.glob(RT, "//README.md", "docs/team").matches().stream()
                        .map(FileInfo::path)
                        .toList());
        verify(exact).exists(RT, "/team/README.md");
        verify(subdir).glob(RT, "//README.md", "/");
        assertTrue(inner.glob(RT, "//README.md", "team").matches().isEmpty());
    }

    @Test
    void remoteSearchMatchesStoredKeysWithoutHostPathRules() {
        var fs = new RemoteFilesystem(new InMemoryStore(), List.of("portable"));
        for (String key :
                List.of(
                        "docs/runbook:api.md",
                        "docs/runbook:API.md",
                        "docs/team//runbook:api.md")) {
            assertTrue(fs.write(RT, key, "needle").isSuccess());
        }

        assertEquals(
                List.of("/docs/team//runbook:api.md"),
                fs.glob(RT, "team//runbook:[a-c]p?.{md,txt}", "docs").matches().stream()
                        .map(file -> file.path())
                        .toList());
        assertEquals(
                List.of("/docs/runbook:api.md", "/docs/team//runbook:api.md"),
                fs.glob(RT, "**/runbook:api.md", "docs").matches().stream()
                        .map(file -> file.path())
                        .toList());
        assertEquals(
                Set.of("/docs/runbook:api.md", "/docs/team//runbook:api.md"),
                fs.grep(RT, "needle", "docs", "**/runbook:api.md").matches().stream()
                        .map(match -> match.path())
                        .collect(Collectors.toSet()));
    }

    @Test
    void remoteGlobPreservesEscapesAndRejectsMalformedPatterns() {
        var fs = new RemoteFilesystem(new InMemoryStore());
        for (String key :
                List.of("docs/a-+.md", "docs/aa+.md", "docs/ab+.md", "docs/a-b.md", "docs/0.md")) {
            assertTrue(fs.write(RT, key, key).isSuccess());
        }
        assertEquals(
                List.of("/docs/a-+.md", "/docs/aa+.md"),
                fs.glob(RT, "a[-a]\\+.{md,txt}", "docs").matches().stream()
                        .map(file -> file.path())
                        .toList());
        assertEquals(
                List.of("/docs/0.md"),
                fs.glob(RT, "[!^-a].md", "docs").matches().stream()
                        .map(file -> file.path())
                        .toList());
        assertTrue(fs.write(RT, "docs/..md", "allowed endpoint").isSuccess());
        assertEquals(
                List.of("/docs/..md"),
                fs.glob(RT, "[.-/].md", "docs").matches().stream().map(FileInfo::path).toList());
        assertEquals(
                List.of("/docs/..md"),
                fs.glob(RT, "[.-\\.].md", "docs").matches().stream().map(FileInfo::path).toList());
        for (String invalid :
                List.of("[a-b-c]", "[z-a]", "[a/b]", "[A-[]", "{a,{b,c}}", "name\\")) {
            assertThrows(PatternSyntaxException.class, () -> fs.glob(RT, invalid, "docs"));
        }
    }

    @Test
    void compositeRootSearchKeepsBackendKeySpelling() {
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "///file.md", "content").isSuccess());
        var composite = new CompositeFilesystem(remote, Map.of());
        assertEquals(
                List.of("///file.md"),
                composite.glob(RT, "**//file.md", "/").matches().stream()
                        .map(file -> file.path())
                        .toList());
    }

    @Test
    void replayUsesHostMatchingWithoutChangingOtherBackendsKeyLookup() {
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "/team//file.md", "content").isSuccess());
        var historical =
                new RemoteFilesystem(
                        new InMemoryStore() {
                            @Override
                            public boolean requiresLegacyFilesystemReplay() {
                                return true;
                            }
                        });
        var composite = new CompositeFilesystem(remote, Map.of("legacy/", historical));
        assertTrue(remote.glob(RT, "team/file.md", "/").matches().isEmpty());
        assertEquals(
                List.of("/team//file.md"),
                composite.glob(RT, "team/file.md", "/").matches().stream()
                        .map(file -> file.path())
                        .toList());
        assertTrue(remote.glob(RT, "team/file.md", "/").matches().isEmpty());
        var nested =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("docs/", remote));
        var outer = new CompositeFilesystem(nested, Map.of("legacy/", historical));
        assertEquals(
                List.of("docs/team//file.md"),
                outer.glob(RT, "docs/team/file.md", "/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @Test
    void negatedClassUsesTheCandidatesOriginWhenFoldingRemovesAMatch() {
        var local = mock(LocalFilesystem.class);
        var remote = new RemoteFilesystem(new InMemoryStore());
        for (String pattern : List.of("[!a].md", "[!a-z].md", "[a-z].md")) {
            boolean positive = pattern.equals("[a-z].md");
            var matcher =
                    new WorkspaceGlob.MountMatcher(
                            pattern, true, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            assertEquals(positive, matcher.matches(local, RT, "/A.md", "team/A.md"), pattern);
            assertEquals(!positive, matcher.matches(remote, RT, "/A.md", "team/A.md"), pattern);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsNegatedClassesKeepOnlyVisibleLocalAndRemoteMatches(@TempDir Path dir)
            throws Exception {
        Files.writeString(dir.resolve("A.md"), "local");
        Files.writeString(dir.resolve("B.md"), "local");
        var local = new LocalFilesystem(dir, true);
        var remote = new RemoteFilesystem(new InMemoryStore());
        for (String file : List.of("A.md", "a.md", "B.md")) {
            assertTrue(remote.write(RT, file, "remote").isSuccess());
        }
        var empty = new RemoteFilesystem(new InMemoryStore());
        var mounted =
                new CompositeFilesystem(empty, Map.of("team/host/", local, "team/store/", remote));
        for (String scope : List.of("/", "team")) {
            assertEquals(
                    List.of("team/host/B.md", "team/store/A.md", "team/store/B.md"),
                    mounted.glob(RT, "[!a].md", scope).matches().stream()
                            .map(FileInfo::path)
                            .toList());
            assertEquals(
                    List.of("team/store/A.md", "team/store/B.md"),
                    mounted.glob(RT, "[!a-z].md", scope).matches().stream()
                            .map(FileInfo::path)
                            .toList());
        }
        var exact = new CompositeFilesystem(remote, Map.of("A.md", local));
        assertEquals(
                List.of("/B.md"),
                exact.glob(RT, "[!a].md", "/").matches().stream().map(FileInfo::path).toList());
        var reversed = new CompositeFilesystem(local, Map.of("A.md", remote));
        assertEquals(
                List.of("/B.md", "A.md"),
                reversed.glob(RT, "[!a].md", "/").matches().stream().map(FileInfo::path).toList());
    }

    @Test
    void overlayGlobReusesTheUpperKeyListingForCaseOnlyLowerHits() {
        var store = spy(new InMemoryStore());
        var upper = new RemoteFilesystem(store);
        var lower = mock(LocalFilesystem.class);
        var paths = IntStream.range(0, 100).mapToObj(i -> "/doc-" + i + ".MD").toList();
        when(lower.globDetailed(RT, "*.md", "/"))
                .thenReturn(
                        ListingResult.of(
                                GlobResult.success(
                                        paths.stream()
                                                .map(p -> FileInfo.ofFile(p, 1, ""))
                                                .toList())));
        // Slashless persisted files and implied directories both shadow an exact lower spelling.
        store.put(List.of("filesystem"), "doc-0.MD", Map.of("content", "upper"));
        assertTrue(upper.write(RT, "doc-1.MD/child", "upper").isSuccess());
        assertTrue(upper.write(RT, "DOC-2.MD", "different key").isSuccess());
        clearInvocations(store);
        var fs = new OverlayFilesystem(new BakedContextFilesystem(upper, RT), lower);
        assertEquals(
                paths.subList(2, 100),
                fs.glob(RT, "*.md", "/").matches().stream().map(FileInfo::path).toList());
        verify(store, times(2)).listKeys(any(), anyString(), anyInt(), anyInt());
        verify(store, never()).get(any(), anyString());
        verify(store, never()).getMany(any(), any());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void mountedCaseOnlyGlobBatchesRemoteOriginChecks(@TempDir Path dir) throws Exception {
        var store = spy(new InMemoryStore());
        var overlay =
                new OverlayFilesystem(new RemoteFilesystem(store), new LocalFilesystem(dir, true));
        var mounted =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("team/docs/", overlay));
        for (int count : List.of(1, 100)) {
            var expected =
                    IntStream.range(0, count).mapToObj(i -> "doc-" + i + ".MD").sorted().toList();
            for (String name : expected) {
                Files.writeString(dir.resolve(name), "local");
            }
            for (String scope : List.of("/", "team")) {
                clearInvocations(store);
                assertEquals(
                        expected.stream().map(name -> "team/docs/" + name).toList(),
                        mounted.glob(RT, "*.md", scope).matches().stream()
                                .map(FileInfo::path)
                                .toList());
                verify(store, times(2)).listKeys(any(), anyString(), anyInt(), anyInt());
                verify(store, never()).get(any(), anyString());
                verify(store, never()).getMany(any(), any());
            }
        }
    }

    @Test
    void mountedOriginChecksStayWithinTheirRouteAndBakedNamespace() {
        var store = spy(new InMemoryStore());
        var upper = new RemoteFilesystem(store, rc -> List.of(rc.getUserId()));
        var local = mock(LocalFilesystem.class);
        var matcher =
                new WorkspaceGlob.MountMatcher(
                        "*.md", true, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        var left = RuntimeContext.builder().userId("left").build();
        var right = RuntimeContext.builder().userId("right").build();
        store.put(List.of("left"), "sub/doc-0.MD", Map.of("content", "override"));
        store.put(List.of("right"), "/sub/doc-1.MD/child", Map.of("content", "implicit directory"));
        var overlay = new OverlayFilesystem(upper, local);
        var mounted =
                new CompositeFilesystem(
                        local,
                        Map.of(
                                "left/", new BakedContextFilesystem(overlay, left),
                                "right/", new BakedContextFilesystem(overlay, right)));
        var origins = mounted.globOrigins(RT, "/");
        clearInvocations(store);
        for (int i = 0; i < 100; i++) {
            String file = "/sub/doc-" + i + ".MD";
            assertEquals(i != 0, matcher.matches(origins, "left" + file, "left" + file));
            assertEquals(i != 1, matcher.matches(origins, "right" + file, "right" + file));
        }
        verify(store, times(4)).listKeys(any(), anyString(), anyInt(), anyInt());
        verify(store, never()).get(any(), anyString());
        verify(store, never()).getMany(any(), any());
    }

    @Test
    void nestedExactMountChecksTheFileWithoutEnumeratingUnrelatedKeys(@TempDir Path dir)
            throws Exception {
        var store = spy(new InMemoryStore());
        store.put(List.of(), "/unrelated/file", Map.of("content", "other"));
        Files.writeString(dir.resolve("Guide.MD"), "local");
        var local = new LocalFilesystem(dir, true);
        var overlay = new OverlayFilesystem(new RemoteFilesystem(store), local);
        var inner = new CompositeFilesystem(local, Map.of("Guide.MD", overlay));
        var outer = new CompositeFilesystem(local, Map.of("team/", inner));
        var matcher =
                new WorkspaceGlob.MountMatcher(
                        "*.md", true, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

        clearInvocations(store);
        assertTrue(matcher.matches(outer.globOrigins(RT, "/"), "team/Guide.MD", "team/Guide.MD"));
        verify(store, never()).listKeys(any(), eq(""), anyInt(), anyInt());
        verify(store, never()).listKeys(any(), eq("/"), anyInt(), anyInt());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void hybridGlobMatchesLocalButNotRemoteNamesWithDifferentCase(@TempDir Path tmp)
            throws Exception {
        Path template = Files.createDirectory(tmp.resolve("template"));
        Files.writeString(template.resolve("LOCAL.MD"), "host template");
        Files.writeString(template.resolve("SHADOWED.MD"), "must remain hidden");
        var remote = new RemoteFilesystem(new InMemoryStore());
        assertTrue(remote.write(RT, "remote.MD", "remote").isSuccess());
        assertTrue(remote.write(RT, "SHADOWED.MD", "visible remote").isSuccess());
        var overlay = new OverlayFilesystem(remote, new LocalFilesystem(template, true));
        var composite =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("docs/team/", overlay));

        for (String scope : List.of("/", "docs", "docs/team")) {
            assertEquals(
                    List.of("docs/team/LOCAL.MD"),
                    composite.glob(RT, "*.md", scope).matches().stream()
                            .map(file -> file.path())
                            .toList());
        }

        Files.writeString(template.resolve("README.MD"), "project");
        var local = new LocalFilesystem(template, true);
        var projectView =
                new ProjectAwareOverlay(
                        new LocalFilesystemWithShell(template), local, local, template, null);
        var mountedProject =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("mounted/", projectView));
        assertEquals(
                List.of("mounted/README.MD"),
                mountedProject.glob(RT, "mounted/readme.md", "/").matches().stream()
                        .map(FileInfo::path)
                        .toList());

        Files.writeString(template.resolve("AGENTS.md"), "host template");
        var exact =
                new CompositeFilesystem(
                        remote, Map.of("AGENTS.md", new LocalFilesystem(template, true)));
        assertEquals(
                List.of("AGENTS.md"),
                exact.glob(RT, "agents.md", "/").matches().stream().map(FileInfo::path).toList());
    }

    @Test
    void compositeGlobMatchesFullMountedKeysFromRootAndAncestor() {
        var root = new RemoteFilesystem(new InMemoryStore(), List.of("root"));
        var mounted = new RemoteFilesystem(new InMemoryStore(), List.of("mount"));
        var fs =
                new CompositeFilesystem(
                        root, Map.of("docs/team/", mounted, "docs/runbook:api.md", root));
        assertTrue(fs.write(RT, "docs/team/chapter//runbook:api.md", "mount").isSuccess());
        assertTrue(fs.write(RT, "docs/runbook:api.md", "exact").isSuccess());

        for (String scope : List.of("/", "docs")) {
            assertEquals(
                    List.of("docs/team/chapter//runbook:api.md"),
                    fs.glob(RT, "team/chapter//runbook:api.md", scope).matches().stream()
                            .map(file -> file.path())
                            .toList());
            assertEquals(
                    List.of("docs/runbook:api.md", "docs/team/chapter//runbook:api.md"),
                    fs.glob(RT, "runbook:api.md", scope).matches().stream()
                            .map(file -> file.path())
                            .toList());
        }
        assertTrue(fs.glob(RT, "//team/chapter//runbook:api.md", "docs").matches().isEmpty());
    }

    @Test
    void sandboxRootStillFiltersResultsFromShellGlob() {
        var sandbox = mock(BaseSandboxFilesystem.class);
        String pattern = "[^A]*.md";
        when(sandbox.globDetailed(RT, pattern, "/"))
                .thenReturn(
                        ListingResult.of(
                                GlobResult.success(List.of(FileInfo.ofFile("README.md", 6, "")))));
        var composite = new CompositeFilesystem(sandbox, Map.of());
        assertTrue(composite.glob(RT, pattern, "/").matches().isEmpty());
    }

    @Test
    void rootMountSearchRespectsAnOverriddenOverlayGlob() {
        var empty = new RemoteFilesystem(new InMemoryStore());
        var overlay =
                new OverlayFilesystem(empty, empty) {
                    @Override
                    public GlobResult glob(RuntimeContext rc, String pattern, String path) {
                        if (RT.equals(rc)
                                && "/".equals(path)
                                && List.of("README.md", "**/*").contains(pattern)) {
                            return GlobResult.success(List.of(FileInfo.ofFile("README.md", 6, "")));
                        }
                        return super.glob(rc, pattern, path);
                    }
                };
        var composite =
                new CompositeFilesystem(
                        new RemoteFilesystem(new InMemoryStore()), Map.of("mounted/", overlay));
        assertEquals(
                List.of("mounted/README.md"),
                composite.glob(RT, "mounted/README.md", "/").matches().stream()
                        .map(FileInfo::path)
                        .toList());
    }

    @Test
    void local_glob_plainPattern_matchesFilesInSearchRootAndSubdirectories(@TempDir Path tmp)
            throws Exception {
        Path memoryDir = Files.createDirectories(tmp.resolve("memory"));
        Files.writeString(memoryDir.resolve("2026-05-13.md"), "daily note");
        Files.createDirectories(memoryDir.resolve("sub"));
        Files.writeString(memoryDir.resolve("sub").resolve("2026-05-14.md"), "next note");

        LocalFilesystem fs = new LocalFilesystem(tmp);
        GlobResult result = fs.glob(RT, "*.md", "memory");

        assertTrue(result.isSuccess());
        Set<String> relPaths =
                result.matches().stream()
                        .map(fi -> fi.path().replace('\\', '/'))
                        .collect(Collectors.toSet());

        assertEquals(Set.of("memory/2026-05-13.md", "memory/sub/2026-05-14.md"), relPaths);
    }

    @Test
    void remote_glob_plainPattern_matchesFilesInSearchRootAndSubdirectories() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("test-ns");
        store.put(ns, "/agents/demo-session.log.jsonl", Map.of("content", "root log"));
        store.put(ns, "/agents/sub/demo-session.log.jsonl", Map.of("content", "sub log"));

        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        GlobResult result = fs.glob(RT, "*.log.jsonl", "agents");

        assertTrue(result.isSuccess());
        Set<String> paths =
                result.matches().stream()
                        .map(fi -> fi.path().replace('\\', '/'))
                        .collect(Collectors.toSet());
        assertEquals(
                Set.of("/agents/demo-session.log.jsonl", "/agents/sub/demo-session.log.jsonl"),
                paths);
    }

    @Test
    void remote_glob_recursivePattern_matchesFilesInSearchRootAndSubdirectories() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("test-ns");
        store.put(ns, "/hello.txt", Map.of("content", "root file"));
        store.put(ns, "/reports/hello.txt", Map.of("content", "nested file"));
        store.put(ns, "/hello.md", Map.of("content", "different extension"));

        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        GlobResult result = fs.glob(RT, "**/hello.txt", "/");

        assertTrue(result.isSuccess());
        Set<String> paths =
                result.matches().stream()
                        .map(fi -> fi.path().replace('\\', '/'))
                        .collect(Collectors.toSet());
        assertEquals(Set.of("/hello.txt", "/reports/hello.txt"), paths);

        GlobResult wildcardResult = fs.glob(RT, "**/*.txt", "/");
        assertTrue(wildcardResult.isSuccess());
        Set<String> wildcardPaths =
                wildcardResult.matches().stream()
                        .map(fi -> fi.path().replace('\\', '/'))
                        .collect(Collectors.toSet());
        assertEquals(Set.of("/hello.txt", "/reports/hello.txt"), wildcardPaths);
    }

    @Test
    void remote_glob_doubleStar_matchesFilesInSearchRootAndSubdirectories() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("test-ns");
        store.put(ns, "/root.txt", Map.of("content", "root file"));
        store.put(ns, "/reports/nested.txt", Map.of("content", "nested file"));

        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        GlobResult result = fs.glob(RT, "**", "/");

        assertTrue(result.isSuccess());
        Set<String> paths =
                result.matches().stream()
                        .map(fi -> fi.path().replace('\\', '/'))
                        .collect(Collectors.toSet());
        assertEquals(Set.of("/root.txt", "/reports/nested.txt"), paths);
    }
}
