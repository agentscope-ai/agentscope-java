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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.AtomicJournalStorage;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that {@link CompositeFilesystem#uploadFiles} faithfully propagates each backend's
 * per-file response (success or failure) instead of wrapping every result in success.
 */
class CompositeFilesystemTest {

    private static final RuntimeContext CTX = RuntimeContext.empty();

    @TempDir Path tmp;

    @Test
    void streamingTransfersRouteDirectlyWithTheCallerContextAndStreams() {
        RuntimeContext context = RuntimeContext.builder().userId("alice").sessionId("s1").build();
        AbstractFilesystem local = mock(AbstractFilesystem.class);
        AbstractFilesystem memories = mock(AbstractFilesystem.class);
        CompositeFilesystem composite =
                new CompositeFilesystem(local, Map.of("memories/", memories));
        InputStream source = mock(InputStream.class);
        OutputStream sink = mock(OutputStream.class);
        when(memories.uploadFile(context, "/note.bin", source, 8))
                .thenReturn(
                        FileUploadResponse.success("/note.bin"),
                        FileUploadResponse.fail("/note.bin", "upload failed"));
        when(memories.downloadFile(context, "/note.bin", sink))
                .thenReturn(
                        FileDownloadResponse.success("/note.bin"),
                        FileDownloadResponse.fail("/note.bin", "download failed"));

        FileUploadResponse upload = composite.uploadFile(context, "memories/note.bin", source, 8);
        FileDownloadResponse download = composite.downloadFile(context, "/memories/note.bin", sink);
        assertTrue(upload.isSuccess());
        assertEquals("memories/note.bin", upload.path());
        assertTrue(download.isSuccess());
        assertEquals("/memories/note.bin", download.path());
        FileUploadResponse failedUpload =
                composite.uploadFile(context, "memories/note.bin", source, 8);
        FileDownloadResponse failedDownload =
                composite.downloadFile(context, "/memories/note.bin", sink);
        assertEquals("memories/note.bin", failedUpload.path());
        assertEquals("upload failed", failedUpload.error());
        assertEquals("/memories/note.bin", failedDownload.path());
        assertEquals("download failed", failedDownload.error());

        verify(memories, times(2)).uploadFile(context, "/note.bin", source, 8);
        verify(memories, times(2)).downloadFile(context, "/note.bin", sink);
        verifyNoMoreInteractions(memories);
        verifyNoInteractions(local, source, sink);
    }

    @Test
    void explicitJournalBackendDoesNotChangeFileRouting() {
        var local = mock(AbstractFilesystem.class);
        var sessions = mock(AbstractFilesystem.class);
        var storage = mock(AtomicJournalStorage.class);
        when(sessions.journalStorage(CTX)).thenReturn(storage);
        var composite = new CompositeFilesystem(local, Map.of("agents/", local), sessions);
        assertSame(storage, composite.journalStorage(CTX));
        assertSame(local, composite.filesystemFor("agents/test"));
    }

    @Test
    void legacyConstructorPreservesJournalBackendSelection() {
        var local = mock(AbstractFilesystem.class);
        var routed = mock(AbstractFilesystem.class);
        var localStorage = mock(AtomicJournalStorage.class);
        var routedStorage = mock(AtomicJournalStorage.class);
        when(local.journalStorage(CTX)).thenReturn(localStorage);
        when(routed.journalStorage(CTX)).thenReturn(routedStorage);
        assertSame(localStorage, new CompositeFilesystem(local, Map.of()).journalStorage(CTX));
        assertSame(
                routedStorage,
                new CompositeFilesystem(local, Map.of("agents/", routed)).journalStorage(CTX));
    }

    @Test
    void unsupportedJournalBackendDoesNotFallBackToLocal() {
        var local = mock(AbstractFilesystem.class);
        var sessions = mock(AbstractFilesystem.class);
        when(sessions.journalStorage(CTX))
                .thenThrow(new UnsupportedOperationException("unsupported"));
        var composite = new CompositeFilesystem(local, Map.of(), sessions);
        assertThrows(UnsupportedOperationException.class, () -> composite.journalStorage(CTX));
        verifyNoInteractions(local);
    }

    @Test
    void anExactFileRouteSearchesAFileStoredWorkspaceRelative() {
        var defaultBackend = mock(AbstractFilesystem.class);
        when(defaultBackend.grep(any(), any(), any(), any()))
                .thenReturn(GrepResult.success(List.of()));
        var remote = new RemoteFilesystem(new InMemoryStore(), List.of("shared"));
        var composite = new CompositeFilesystem(defaultBackend, Map.of("AGENTS.md", remote));

        // Seeded the way WorkspaceManager writes it: no leading slash.
        assertTrue(remote.write(CTX, "AGENTS.md", "hello NEEDLE").isSuccess());

        assertEquals(
                List.of("AGENTS.md"),
                composite.grep(CTX, "NEEDLE", "/", null).matches().stream()
                        .map(GrepMatch::path)
                        .toList());
    }

    @Test
    void listingARoutedDirectoryRebuildsPathsForAStoreThatDropsTheLeadingSlash() {
        var defaultBackend = mock(AbstractFilesystem.class);
        var remote = new RemoteFilesystem(new NormalizingStore(), List.of("shared"));
        var composite = new CompositeFilesystem(defaultBackend, Map.of("skills/", remote));

        assertTrue(composite.write(CTX, "/skills/foo.md", "x").isSuccess());
        // The back end reports the key as stored, without the leading slash.
        assertTrue(
                remote.ls(CTX, "/").entries().stream().anyMatch(fi -> "foo.md".equals(fi.path())));

        assertEquals(
                List.of("skills/foo.md"),
                composite.ls(CTX, "/skills").entries().stream()
                        .map(FileInfo::path)
                        .sorted()
                        .collect(Collectors.toList()));
    }

    @Test
    void uploadFiles_propagatesBackendFailure() {
        AbstractFilesystem failingBackend = mock(AbstractFilesystem.class);
        when(failingBackend.uploadFiles(any(), anyList()))
                .thenReturn(List.of(FileUploadResponse.fail("/notes.md", "disk full")));

        AbstractFilesystem defaultBackend = mock(AbstractFilesystem.class);

        CompositeFilesystem composite =
                new CompositeFilesystem(defaultBackend, Map.of("/memories/", failingBackend));

        List<FileUploadResponse> resp =
                composite.uploadFiles(
                        CTX,
                        List.of(
                                Map.entry(
                                        "/memories/notes.md",
                                        "hello".getBytes(StandardCharsets.UTF_8))));

        assertEquals(1, resp.size());
        FileUploadResponse r = resp.get(0);
        assertFalse(r.isSuccess(), "backend failure must propagate to caller");
        assertEquals(
                "/memories/notes.md",
                r.path(),
                "response path must be the caller's view, not the backend-internal path");
        assertEquals("disk full", r.error(), "backend error message must propagate verbatim");
    }

    @Test
    void uploadFiles_propagatesBackendSuccess() {
        AbstractFilesystem store = mock(AbstractFilesystem.class);
        when(store.uploadFiles(any(), anyList()))
                .thenReturn(List.of(FileUploadResponse.success("/notes.md")));

        AbstractFilesystem defaultBackend = mock(AbstractFilesystem.class);

        CompositeFilesystem composite =
                new CompositeFilesystem(defaultBackend, Map.of("/memories/", store));

        List<FileUploadResponse> resp =
                composite.uploadFiles(
                        CTX,
                        List.of(
                                Map.entry(
                                        "/memories/notes.md",
                                        "hello".getBytes(StandardCharsets.UTF_8))));

        assertEquals(1, resp.size());
        FileUploadResponse r = resp.get(0);
        assertTrue(r.isSuccess());
        assertEquals("/memories/notes.md", r.path());
    }

    /**
     * Regression for the marketplace-install bug: {@code AgentSkillsController} writes via
     * {@code WorkspaceManager.writeUtf8WorkspaceRelative} (which strips leading slashes and
     * uploads under {@code "skills/foo/SKILL.md"}), then immediately reads back through the
     * {@link AbstractFilesystem} contract with a leading slash ({@code "/skills/foo/SKILL.md"}).
     * Both calls must route to the same backend regardless of leading-slash convention; if not,
     * the read falls through to the default store, returns failure, the Mono emits no value,
     * and the frontend chokes on an empty response body.
     */
    @Test
    void routes_normalizeLeadingSlash_betweenWriteAndRead() throws Exception {
        Path workspace = tmp.resolve("workspace");
        Path skillsBacking = tmp.resolve("skills-backing");
        Files.createDirectories(workspace);
        Files.createDirectories(skillsBacking);

        LocalFilesystem defaultBackend = new LocalFilesystem(workspace, false, 10, null);
        LocalFilesystem skillsBackend = new LocalFilesystem(skillsBacking, true, 10, null);

        // Routes registered without a leading slash, matching RemoteFilesystemSpec's convention.
        CompositeFilesystem composite =
                new CompositeFilesystem(defaultBackend, Map.of("skills/", skillsBackend));

        // Write via the WorkspaceManager-style call (no leading slash).
        List<FileUploadResponse> upload =
                composite.uploadFiles(
                        CTX,
                        List.of(
                                Map.entry(
                                        "skills/foo/SKILL.md",
                                        "hello".getBytes(StandardCharsets.UTF_8))));
        assertTrue(upload.get(0).isSuccess(), "upload should succeed via prefix route");

        // Read via the AbstractFilesystem contract (leading slash) — must hit the same store.
        ReadResult viaSlash = composite.read(CTX, "/skills/foo/SKILL.md", 0, Integer.MAX_VALUE);
        assertTrue(viaSlash.isSuccess(), "leading-slash read must route to skills backend");
        assertEquals("hello", viaSlash.fileData().content());

        // And the no-leading-slash form must keep working too.
        ReadResult viaNoSlash = composite.read(CTX, "skills/foo/SKILL.md", 0, Integer.MAX_VALUE);
        assertTrue(viaNoSlash.isSuccess());
        assertEquals("hello", viaNoSlash.fileData().content());

        // exists() must agree on both conventions.
        assertTrue(composite.exists(CTX, "/skills/foo/SKILL.md"));
        assertTrue(composite.exists(CTX, "skills/foo/SKILL.md"));
    }

    /**
     * Regression for the workspace file-tree bug: the platform's {@code
     * AgentWorkspaceController#tree} (and any other caller listing the whole workspace) invokes
     * {@code glob("**&#47;*", "/")}. Java NIO's {@code PathMatcher} for {@code **&#47;*} requires
     * at least one separator, so root-level exact-file routes (like {@code AGENTS.md} /
     * {@code MEMORY.md} / {@code tools.json}) would never satisfy the recursive matcher alone.
     * The composite must apply a "direct" matcher fallback (stripping the leading {@code **&#47;})
     * so depth-1 entries are surfaced too — otherwise the UI's workspace tree silently drops
     * those files.
     */
    @Test
    void globRecursiveRoot_includesExactFileRoutes() throws Exception {
        Path workspace = tmp.resolve("workspace");
        Files.createDirectories(workspace);
        // Template files at the workspace root that the exact-file routes overlay.
        Files.writeString(workspace.resolve("AGENTS.md"), "# Agents");
        Files.writeString(workspace.resolve("MEMORY.md"), "# Memory");
        Files.writeString(workspace.resolve("tools.json"), "{}");
        // Plus a prefix-route directory with a child, to ensure both shapes coexist.
        Path skillsDir = workspace.resolve("skills");
        Files.createDirectories(skillsDir.resolve("example"));
        Files.writeString(skillsDir.resolve("example").resolve("SKILL.md"), "skill");

        LocalFilesystem defaultBackend = new LocalFilesystem(workspace, false, 10, null);
        // Exact-file routes are backed by a virtualMode LocalFilesystem rooted at the workspace
        // so `exists("/AGENTS.md")` resolves to `workspace/AGENTS.md`, mirroring
        // {@link
        // io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec#exactFileOverlay}.
        LocalFilesystem workspaceTemplate = new LocalFilesystem(workspace, true, 10, null);
        LocalFilesystem skillsRoute = new LocalFilesystem(skillsDir, true, 10, null);

        // Preserve declaration order so exact-file routes ("AGENTS.md", ...) sort ahead of the
        // prefix route in the iteration when relevant.
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        routes.put("AGENTS.md", workspaceTemplate);
        routes.put("MEMORY.md", workspaceTemplate);
        routes.put("tools.json", workspaceTemplate);
        routes.put("skills/", skillsRoute);
        CompositeFilesystem composite = new CompositeFilesystem(defaultBackend, routes);

        GlobResult gr = composite.glob(CTX, "**/*", "/");
        assertTrue(gr.isSuccess(), "recursive root glob must succeed");
        List<String> paths = gr.matches().stream().map(FileInfo::path).collect(Collectors.toList());

        // The root-level exact-file routes must appear in the tree — this is what the
        // workspace-tree UI surfaces and what regressed before the fix.
        assertTrue(paths.contains("AGENTS.md"), "AGENTS.md missing from glob result: " + paths);
        assertTrue(paths.contains("MEMORY.md"), "MEMORY.md missing from glob result: " + paths);
        assertTrue(paths.contains("tools.json"), "tools.json missing from glob result: " + paths);
        // Prefix-route content must keep working.
        assertTrue(
                paths.stream().anyMatch(p -> p.endsWith("skills/example/SKILL.md")),
                "prefix-route child missing: " + paths);

        // Sanity-check that a more selective glob still filters correctly — root-level *.json
        // matches tools.json but not AGENTS.md.
        GlobResult jsonGlob = composite.glob(CTX, "**/*.json", "/");
        List<String> jsonPaths =
                jsonGlob.matches().stream().map(FileInfo::path).collect(Collectors.toList());
        assertTrue(jsonPaths.contains("tools.json"));
        assertFalse(
                jsonPaths.contains("AGENTS.md"), "AGENTS.md must not match *.json: " + jsonPaths);
    }
}
