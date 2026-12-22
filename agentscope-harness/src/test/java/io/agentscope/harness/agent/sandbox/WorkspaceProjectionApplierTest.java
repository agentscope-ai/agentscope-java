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
package io.agentscope.harness.agent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceProjectionApplierTest {

    @TempDir Path tempDir;

    @Test
    void build_returnsNullWhenNoProjectionEntry() throws Exception {
        WorkspaceSpec spec = new WorkspaceSpec();
        spec.getEntries().clear();
        assertNull(WorkspaceProjectionApplier.build(spec));
    }

    @Test
    void defaultDockerProjectionKeepsTemplateCopiesInTheWorkspace() throws Exception {
        Path host = Files.createDirectory(tempDir.resolve("host"));
        Files.writeString(host.resolve("AGENTS.md"), "project rules");
        Files.writeString(host.resolve("MEMORY.md"), "runtime memory");
        Files.createDirectory(host.resolve("skills"));
        Files.writeString(host.resolve("skills/SKILL.md"), "skill template");
        Files.createDirectory(host.resolve("knowledge"));
        Files.writeString(host.resolve("knowledge/spec.md"), "reference material");
        Files.createDirectory(host.resolve("plans"));
        Files.writeString(host.resolve("plans/PLAN.md"), "runtime plan");

        var spec = new DockerFilesystemSpec().toSandboxContext(host).getWorkspaceSpec();
        var projection = WorkspaceProjectionApplier.build(spec);
        Path projected = Files.createDirectory(tempDir.resolve("projected"));
        WorkspaceArchiveExtractor.extractTarArchive(
                projected, new ByteArrayInputStream(projection.tarBytes()));

        assertEquals("project rules", Files.readString(projected.resolve("AGENTS.md")));
        assertEquals("skill template", Files.readString(projected.resolve("skills/SKILL.md")));
        assertEquals(
                "reference material", Files.readString(projected.resolve("knowledge/spec.md")));
        assertFalse(Files.exists(projected.resolve("MEMORY.md")));
        assertFalse(Files.exists(projected.resolve("plans/PLAN.md")));
    }

    @Test
    void build_excludesRuntimeJournalsFromProjectedTrees() throws Exception {
        Path source = tempDir.resolve("workspace");
        Path runtime = source.resolve("skills/.agentscope-runtime");
        Files.createDirectories(runtime);
        Files.writeString(runtime.resolve("head.json"), "runtime state");
        Files.writeString(source.resolve("skills/SKILL.md"), "skill");

        var payload =
                WorkspaceProjectionApplier.build(
                        projectionOf(source, "skills", "skills/.agentscope-runtime/head.json"));
        assertEquals(List.of("skills/SKILL.md"), payload.paths());
    }

    @Test
    void build_appliesRuntimeExclusionRelativeToTheProjectionSource() throws Exception {
        Path source = Files.createDirectories(tempDir.resolve(".agentscope-runtime/workspace"));
        Files.writeString(source.resolve("AGENTS.md"), "workspace template");
        Path runtime = Files.createDirectory(source.resolve(".agentscope-runtime"));
        Files.writeString(runtime.resolve("head.json"), "runtime state");
        assertEquals(
                List.of("AGENTS.md"),
                WorkspaceProjectionApplier.build(projectionOf(source, "AGENTS.md", ".")).paths());
    }

    @Test
    void build_excludesAProjectionRootInsideTheJournalTree() throws Exception {
        Path runtime = Files.createDirectories(tempDir.resolve(".agentscope-runtime/agents/agent"));
        Files.writeString(runtime.resolve("head.json"), "runtime state");
        assertTrue(WorkspaceProjectionApplier.build(projectionOf(runtime, ".")).paths().isEmpty());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void build_preservesDepthFirstOrderForEquivalentArchivePaths() throws Exception {
        Path source = Files.createDirectory(tempDir.resolve("workspace"));
        Path nested = Files.createDirectories(source.resolve("a/b")).resolve("file.txt");
        Path literal = Files.createDirectory(source.resolve("a\\b")).resolve("file.txt");
        Files.writeString(nested, "nested");
        Files.writeString(literal, "literal");
        String expected;
        try (var walk = Files.walk(source)) {
            var selected = walk.filter(Files::isRegularFile).reduce((first, last) -> last);
            expected = Files.readString(selected.orElseThrow());
        }
        var payload = WorkspaceProjectionApplier.build(projectionOf(source, "."));
        assertEquals(List.of("a/b/file.txt"), payload.paths());
        Path destination = Files.createDirectory(tempDir.resolve("projected"));
        WorkspaceArchiveExtractor.extractTarArchive(
                destination, new ByteArrayInputStream(payload.tarBytes()));
        assertEquals(expected, Files.readString(destination.resolve("a/b/file.txt")));
    }

    @Test
    void build_skipsPrivateRuntimeDirectoryWithoutOpeningIt() throws Exception {
        Path runtime = Files.createDirectory(tempDir.resolve(".agentscope-runtime"));
        assumeTrue(supportsPosix(runtime));
        Files.writeString(tempDir.resolve("AGENTS.md"), "workspace template");
        var initial = Files.getPosixFilePermissions(runtime);
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("---------"));
        try {
            assumeTrue(!Files.isReadable(runtime));
            assertEquals(
                    List.of("AGENTS.md"),
                    WorkspaceProjectionApplier.build(projectionOf(tempDir, ".")).paths());
        } finally {
            Files.setPosixFilePermissions(runtime, initial);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void build_excludesWindowsJunctionToPrivateRuntimeDirectory() throws Exception {
        Path source = Files.createDirectory(tempDir.resolve("workspace"));
        Path runtime = Files.createDirectory(tempDir.resolve(".agentscope-runtime"));
        Files.writeString(runtime.resolve("head.json"), "runtime state");
        Files.writeString(source.resolve("AGENTS.md"), "workspace template");
        Path junction = source.resolve("linked-directory");
        Process create =
                new ProcessBuilder(
                                "cmd",
                                "/c",
                                "mklink",
                                "/J",
                                junction.toString(),
                                runtime.toString())
                        .redirectErrorStream(true)
                        .start();
        create.getInputStream().readAllBytes();
        assumeTrue(create.waitFor() == 0 && Files.isDirectory(junction));
        try {
            assertEquals(
                    List.of("AGENTS.md"),
                    WorkspaceProjectionApplier.build(projectionOf(source, ".")).paths());
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void compatConstructorKeepsThePreManifestThreeArgumentShape() {
        // Source and binary compatibility: the three-argument constructor predates the
        // recorded path list and must keep compiling and linking for existing callers.
        WorkspaceProjectionApplier.ProjectionPayload payload =
                new WorkspaceProjectionApplier.ProjectionPayload("h", new byte[0], 0);
        assertEquals("h", payload.hash());
        assertEquals(0, payload.fileCount());
        assertTrue(payload.paths().isEmpty());
    }

    @Test
    void build_producesDeterministicHashAndTar() throws Exception {
        Path source = tempDir.resolve("source");
        Files.createDirectories(source.resolve("skills/java"));
        Files.writeString(source.resolve("AGENTS.md"), "v1");
        Files.writeString(source.resolve("skills/java/SKILL.md"), "skill");
        Files.writeString(source.resolve("other.txt"), "ignored");

        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(source.toString());
        projection.setIncludeRoots(java.util.List.of("AGENTS.md", "skills"));

        WorkspaceSpec spec = new WorkspaceSpec();
        spec.getEntries().put("__workspace_projection__", projection);

        WorkspaceProjectionApplier.ProjectionPayload p1 = WorkspaceProjectionApplier.build(spec);
        WorkspaceProjectionApplier.ProjectionPayload p2 = WorkspaceProjectionApplier.build(spec);
        assertNotNull(p1);
        assertNotNull(p2);
        assertEquals(p1.hash(), p2.hash());
        assertEquals(2, p1.fileCount());

        // The entry mode follows the source file instead of a constant: a plain file must not
        // arrive executable in the sandbox on any host, and where the filesystem carries POSIX
        // permissions the entry reproduces them.
        assertEquals(
                supportsPosix(source)
                        ? TarFileModes.toMode(
                                Files.getPosixFilePermissions(source.resolve("AGENTS.md")))
                        : TarFileModes.DEFAULT_FILE_MODE,
                firstEntryMode(p1) & 0777);

        Path dest = tempDir.resolve("dest");
        Files.createDirectories(dest);
        WorkspaceArchiveExtractor.extractTarArchive(dest, new ByteArrayInputStream(p1.tarBytes()));
        assertEquals("v1", Files.readString(dest.resolve("AGENTS.md")));
        assertEquals("skill", Files.readString(dest.resolve("skills/java/SKILL.md")));
    }

    @Test
    void build_narrowedCacheRootsProjectOnlyTheGrantedSubtree() throws Exception {
        // Grant-layer scenario: beta was staged under an earlier, wider grant and still sits
        // on disk; narrowing the .skills-cache include-root to alpha's explicit subtree must
        // keep beta out of the hydrated sandbox workspace.
        Path source = tempDir.resolve("ws");
        Files.createDirectories(source.resolve(".skills-cache/u1/market/alpha"));
        Files.createDirectories(source.resolve(".skills-cache/u1/market/beta"));
        Files.writeString(source.resolve(".skills-cache/u1/market/alpha/SKILL.md"), "alpha");
        Files.writeString(source.resolve(".skills-cache/u1/market/beta/SKILL.md"), "beta");
        Files.writeString(source.resolve("AGENTS.md"), "root");

        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(source.toString());
        projection.setIncludeRoots(java.util.List.of("AGENTS.md", ".skills-cache/u1/market/alpha"));

        WorkspaceSpec spec = new WorkspaceSpec();
        spec.getEntries().put("__workspace_projection__", projection);

        WorkspaceProjectionApplier.ProjectionPayload payload =
                WorkspaceProjectionApplier.build(spec);
        assertNotNull(payload);
        assertEquals(
                2,
                payload.fileCount(),
                "only AGENTS.md and the granted alpha subtree project; beta residue stays out");

        Path dest = tempDir.resolve("dest");
        Files.createDirectories(dest);
        WorkspaceArchiveExtractor.extractTarArchive(
                dest, new ByteArrayInputStream(payload.tarBytes()));
        assertEquals(
                "alpha", Files.readString(dest.resolve(".skills-cache/u1/market/alpha/SKILL.md")));
        assertTrue(
                Files.notExists(dest.resolve(".skills-cache/u1/market/beta")),
                "the ungranted residue must not be hydrated into the sandbox workspace");
    }

    @Test
    void build_keepsTheExecutableBitOnProjectedFiles() throws Exception {
        // A projected shell script has to stay executable inside the sandbox: the backend
        // extracts the payload with tar, so the entry mode is what the file ends up with.
        Path source = tempDir.resolve("source-bin");
        Files.createDirectories(source.resolve("bin"));
        Path script = source.resolve("bin/run.sh");
        Files.writeString(script, "#!/bin/sh\necho hi\n");
        assumeTrue(
                supportsPosix(source),
                "the executable bit can only be expressed on a POSIX filesystem");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));

        WorkspaceProjectionApplier.ProjectionPayload payload =
                WorkspaceProjectionApplier.build(projectionOf(source, "bin"));
        assertNotNull(payload);

        try (TarArchiveInputStream tar =
                new TarArchiveInputStream(new ByteArrayInputStream(payload.tarBytes()))) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertNotNull(entry);
            assertEquals("bin/run.sh", entry.getName());
            assertEquals(
                    0755,
                    entry.getMode() & 0777,
                    "the payload must carry the source permissions, not the tar default");
        }

        Path dest = tempDir.resolve("dest-bin");
        Files.createDirectories(dest);
        WorkspaceArchiveExtractor.extractTarArchive(
                dest, new ByteArrayInputStream(payload.tarBytes()));
        assertTrue(
                Files.isExecutable(dest.resolve("bin/run.sh")),
                "the hydrated file must still be executable");
    }

    @Test
    void build_hashChangesWhenOnlyTheModeChanges() throws Exception {
        // The projection hash gates re-hydration. A chmod that leaves the bytes alone still
        // has to re-project, otherwise the sandbox keeps serving the stale mode.
        Path source = tempDir.resolve("source-chmod");
        Files.createDirectories(source);
        Path script = source.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\n");
        assumeTrue(
                supportsPosix(source),
                "the executable bit can only be expressed on a POSIX filesystem");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rw-r--r--"));

        WorkspaceProjectionApplier.ProjectionPayload before =
                WorkspaceProjectionApplier.build(projectionOf(source, "run.sh"));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        WorkspaceProjectionApplier.ProjectionPayload after =
                WorkspaceProjectionApplier.build(projectionOf(source, "run.sh"));

        assertNotNull(before);
        assertNotNull(after);
        assertNotEquals(before.hash(), after.hash());
    }

    @Test
    void build_hashChangesWhenProjectedContentChanges() throws Exception {
        Path source = tempDir.resolve("source2");
        Files.createDirectories(source);
        Files.writeString(source.resolve("AGENTS.md"), "v1");

        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(source.toString());
        projection.setIncludeRoots(java.util.List.of("AGENTS.md"));

        WorkspaceSpec spec = new WorkspaceSpec();
        spec.getEntries().put("__workspace_projection__", projection);

        WorkspaceProjectionApplier.ProjectionPayload p1 = WorkspaceProjectionApplier.build(spec);
        Files.writeString(source.resolve("AGENTS.md"), "v2");
        WorkspaceProjectionApplier.ProjectionPayload p2 = WorkspaceProjectionApplier.build(spec);

        assertNotNull(p1);
        assertNotNull(p2);
        assertNotEquals(p1.hash(), p2.hash());
    }

    private static WorkspaceSpec projectionOf(Path source, String... includeRoots) {
        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(source.toString());
        projection.setIncludeRoots(java.util.List.of(includeRoots));

        WorkspaceSpec spec = new WorkspaceSpec();
        spec.getEntries().put("__workspace_projection__", projection);
        return spec;
    }

    private static boolean supportsPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static int firstEntryMode(WorkspaceProjectionApplier.ProjectionPayload payload)
            throws Exception {
        try (TarArchiveInputStream tar =
                new TarArchiveInputStream(new ByteArrayInputStream(payload.tarBytes()))) {
            return tar.getNextEntry().getMode();
        }
    }
}
