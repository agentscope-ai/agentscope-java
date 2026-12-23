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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Verifies glob behavior for local and remote filesystem implementations. */
class FilesystemGlobTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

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

        var projectView = mock(ProjectAwareOverlay.class);
        var local = new LocalFilesystem(template, true);
        when(projectView.getUpper()).thenReturn(local);
        when(projectView.getLower()).thenReturn(local);
        when(projectView.glob(RT, "**/*", "/"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("README.MD", 6, ""))));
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
        when(sandbox.glob(RT, pattern, "/"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("README.md", 6, ""))));
        var composite = new CompositeFilesystem(sandbox, Map.of());
        assertTrue(composite.glob(RT, pattern, "/").matches().isEmpty());
    }

    @Test
    void rootMountSearchRespectsAnOverriddenOverlayGlob() {
        var overlay = mock(ProjectAwareOverlay.class);
        when(overlay.glob(RT, "README.md", "/"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("README.md", 6, ""))));
        when(overlay.glob(RT, "**/*", "/"))
                .thenReturn(GlobResult.success(List.of(FileInfo.ofFile("README.md", 6, ""))));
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
