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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PartialFilesystemListingTest {
    private static final RuntimeContext RC = RuntimeContext.empty();

    @ParameterizedTest
    @CsvSource({"true, false", "false, true", "true, true", "false, false"})
    void compositeAggregatesOnlyTheRoutesItSearched(boolean defaultPartial, boolean mountPartial) {
        var base = new PagedFilesystem(defaultPartial);
        var mount = new PagedFilesystem(mountPartial);
        base.write(RC, "scope/base.txt", "hit");
        // The default backend's copy is hidden by the nested directory mount.
        base.write(RC, "scope/mount/obsolete.txt", "hit");
        mount.write(RC, "file.txt", "hit");
        var fs = new CompositeFilesystem(base, Map.of("scope/mount/", mount));
        var visible = List.of("/scope/base.txt", "scope/mount/file.txt");

        for (String path : List.of("/", "/scope")) {
            var glob = fs.globDetailed(RC, "*.txt", path);
            var grep = fs.grepDetailed(RC, "hit", path, null);
            assertEquals(defaultPartial || mountPartial, glob.truncated());
            assertEquals(defaultPartial || mountPartial, grep.truncated());
            assertEquals(
                    visible,
                    glob.result().matches().stream().map(FileInfo::path).sorted().toList());
            assertEquals(
                    visible,
                    grep.result().matches().stream().map(GrepMatch::path).sorted().toList());
        }

        var ls = fs.lsDetailed(RC, "/scope");
        assertEquals(defaultPartial, ls.truncated());
        assertEquals(
                List.of("/scope/base.txt", "scope/mount/"),
                ls.result().entries().stream().map(FileInfo::path).toList());
        var mounted = fs.lsDetailed(RC, "/scope/mount");
        assertEquals(mountPartial, mounted.truncated());
        assertEquals(
                List.of("scope/mount/file.txt"),
                mounted.result().entries().stream().map(FileInfo::path).toList());
        assertEquals(mountPartial, fs.globDetailed(RC, "*.txt", "/scope/mount").truncated());
        assertEquals(mountPartial, fs.grepDetailed(RC, "hit", "/scope/mount", null).truncated());
    }

    @Test
    void exactRouteCanReportAnEmptyGrepPageAtTheRootOrInScope() {
        var mount = new PagedFilesystem(true);
        mount.write(RC, "scope/omitted.txt", "hit");
        var fs =
                new CompositeFilesystem(
                        new PagedFilesystem(false), Map.of("scope/omitted.txt", mount));
        for (String path : List.of("/", "/scope", "/scope/omitted.txt")) {
            var grep = fs.grepDetailed(RC, "hit", path, null);
            assertEquals(new ListingResult<>(GrepResult.success(List.of()), true), grep);
        }
    }

    @Test
    void emptyBackendPagesStayIncompleteThroughRoutedAndBakedViews() {
        var backend = mock(AbstractSandboxFilesystem.class);
        when(backend.lsDetailed(any(), any()))
                .thenReturn(new ListingResult<>(LsResult.success(null), true));
        when(backend.grepDetailed(any(), any(), any(), any()))
                .thenReturn(new ListingResult<>(GrepResult.success(null), true));
        when(backend.globDetailed(any(), any(), any()))
                .thenReturn(new ListingResult<>(GlobResult.success(null), true));
        var fs = new BakedContextFilesystem(new RoutedSandboxFilesystem(backend, Map.of()), RC);
        for (String path : List.of("/", "/scope")) {
            assertEquals(
                    new ListingResult<>(LsResult.success(List.of()), true),
                    fs.lsDetailed(RC, path));
            assertEquals(
                    new ListingResult<>(GrepResult.success(List.of()), true),
                    fs.grepDetailed(RC, "hit", path, null));
            assertEquals(
                    new ListingResult<>(GlobResult.success(List.of()), true),
                    fs.globDetailed(RC, "*", path));
        }
    }

    @Test
    void incompleteNotFoundCannotBeHiddenByAMountedDirectory() {
        var backend = mock(AbstractFilesystem.class);
        String path = "/scope";
        var failure = new ListingResult<>(LsResult.notFound(path), true);
        when(backend.lsDetailed(RC, path)).thenReturn(failure);
        var fs =
                new CompositeFilesystem(
                        backend, Map.of("scope/mount/", new PagedFilesystem(false)));
        assertEquals(failure, fs.lsDetailed(RC, path));
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, true", "true, true", "false, false"})
    void overlayMergesVisibleRowsWhenEitherLayerIsPartial(
            boolean upperPartial, boolean lowerPartial) {
        var upper = new PagedFilesystem(upperPartial);
        var lower = new PagedFilesystem(lowerPartial);
        upper.write(RC, "upper.txt", "hit upper");
        upper.write(RC, "shared.txt", "new content");
        upper.write(RC, "omitted.txt", "new content");
        lower.write(RC, "shared.txt", "hit stale");
        lower.write(RC, "omitted.txt", "hit stale");
        lower.write(RC, "lower.txt", "hit lower");
        var fs = new OverlayFilesystem(upper, lower);
        var truncated = upperPartial || lowerPartial;

        var grep = fs.grepDetailed(RC, "hit", "/", null);
        assertEquals(truncated, grep.truncated());
        assertEquals(
                List.of("hit lower", "hit upper"),
                grep.result().matches().stream().map(GrepMatch::text).sorted().toList());
        assertEquals(
                new ListingResult<>(GrepResult.success(List.of()), truncated),
                fs.grepDetailed(RC, "stale", "/", null));

        var expected =
                upperPartial
                        ? List.of("/lower.txt", "/shared.txt", "/upper.txt")
                        : List.of("/lower.txt", "/omitted.txt", "/shared.txt", "/upper.txt");
        var ls = fs.lsDetailed(RC, "/");
        var glob = fs.globDetailed(RC, "*.txt", "/");
        assertEquals(truncated, ls.truncated());
        assertEquals(truncated, glob.truncated());
        assertEquals(
                expected, ls.result().entries().stream().map(FileInfo::path).sorted().toList());
        assertEquals(
                expected, glob.result().matches().stream().map(FileInfo::path).sorted().toList());
        assertTrue(
                ls.result().entries().stream()
                        .filter(f -> f.path().equals("/shared.txt"))
                        .allMatch(f -> f.size() == "new content".length()));
        assertEquals(
                new ListingResult<>(GlobResult.success(List.of()), truncated),
                fs.globDetailed(RC, "*.png", "/"));
    }

    @Test
    void partialLowerGlobDiscardsAFileShadowedByAnUpperDirectory() {
        var upper = new RemoteFilesystem(new InMemoryStore());
        upper.write(RC, "guide.txt/readme", "new");
        var lower = new PagedFilesystem(true);
        lower.write(RC, "guide.txt", "old");
        lower.write(RC, "visible.txt", "hit");
        var fs = new OverlayFilesystem(upper, lower);
        var glob = fs.globDetailed(RC, "*.txt", "/");
        assertTrue(glob.truncated());
        assertEquals(
                List.of("/visible.txt"),
                glob.result().matches().stream().map(FileInfo::path).toList());
    }

    @Test
    void partialUpperListingChecksTheLowerDirectoryNameForAShadowingFile() {
        var lower = new PagedFilesystem(false);
        lower.write(RC, "omitted.txt/child", "hit");
        var upper = mock(AbstractFilesystem.class);
        when(upper.lsDetailed(RC, "/"))
                .thenReturn(new ListingResult<>(LsResult.success(List.of()), true));
        when(upper.exists(RC, "/omitted.txt")).thenReturn(true);
        var fs = new OverlayFilesystem(upper, lower);
        assertEquals(
                new ListingResult<>(LsResult.success(List.of()), true), fs.lsDetailed(RC, "/"));
    }

    @Test
    void truncatedErrorsTakePrecedenceOverSuccessfulPartialPagesInEitherLayer() {
        var error = mock(AbstractFilesystem.class);
        var ls = new ListingResult<>(LsResult.fail("listing cut short"), true);
        var grep = new ListingResult<>(GrepResult.fail("search cut short"), true);
        var glob = new ListingResult<>(GlobResult.fail("glob cut short"), true);
        when(error.lsDetailed(RC, "/")).thenReturn(ls);
        when(error.grepDetailed(RC, "hit", "/", null)).thenReturn(grep);
        when(error.globDetailed(RC, "*", "/")).thenReturn(glob);
        var partial = new PagedFilesystem(true);
        partial.write(RC, "visible.txt", "hit");
        for (var fs :
                List.of(
                        new OverlayFilesystem(partial, error),
                        new OverlayFilesystem(error, partial))) {
            assertEquals(ls, fs.lsDetailed(RC, "/"));
            assertEquals(grep, fs.grepDetailed(RC, "hit", "/", null));
            assertEquals(glob, fs.globDetailed(RC, "*", "/"));
        }
    }

    /** Returns a successful page that can omit an existing file while retaining its existence. */
    private static final class PagedFilesystem extends RemoteFilesystem {
        private final boolean partial;

        PagedFilesystem(boolean partial) {
            super(new InMemoryStore());
            this.partial = partial;
        }

        private boolean onPage(String path) {
            return !partial || !path.endsWith("/omitted.txt");
        }

        @Override
        public ListingResult<LsResult> lsDetailed(RuntimeContext rc, String path) {
            var result = super.lsDetailed(rc, path).result();
            return new ListingResult<>(
                    LsResult.success(
                            result.entries().stream().filter(f -> onPage(f.path())).toList()),
                    partial);
        }

        @Override
        public ListingResult<GrepResult> grepDetailed(
                RuntimeContext rc, String pattern, String path, String glob) {
            var result = super.grepDetailed(rc, pattern, path, glob).result();
            return new ListingResult<>(
                    GrepResult.success(
                            result.matches().stream().filter(m -> onPage(m.path())).toList()),
                    partial);
        }

        @Override
        public ListingResult<GlobResult> globDetailed(
                RuntimeContext rc, String pattern, String path) {
            var result = super.globDetailed(rc, pattern, path).result();
            return new ListingResult<>(
                    GlobResult.success(
                            result.matches().stream().filter(f -> onPage(f.path())).toList()),
                    partial);
        }
    }
}
