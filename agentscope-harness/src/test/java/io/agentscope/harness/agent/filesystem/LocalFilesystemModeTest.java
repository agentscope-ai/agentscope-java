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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises the three {@link LocalFsMode} paths through {@link LocalFilesystem#read}: that
 * SANDBOXED rejects escaping absolute paths, ROOTED rejects paths outside policy roots, and
 * UNRESTRICTED accepts any absolute path.
 */
class LocalFilesystemModeTest {

    @Test
    void edit_rejectsNullNewString_andEmptyOldString(@TempDir Path workspace) throws IOException {
        Path file = workspace.resolve("f.txt");
        Files.writeString(file, "Hello World");
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, null);
        RuntimeContext rt = RuntimeContext.empty();

        // null is not a deletion: pass "" instead. Uniform across filesystems.
        EditResult nullNew = fs.edit(rt, file.toString(), "World", null, false);
        assertFalse(nullNew.isSuccess());
        assertTrue(nullNew.error().contains("must not be null"));
        assertEquals("Hello World", Files.readString(file), "file must be untouched");

        // "" is a real deletion and keeps the normal occurrence count.
        EditResult emptyNew = fs.edit(rt, file.toString(), "World", "", false);
        assertTrue(emptyNew.isSuccess(), () -> "expected success, got: " + emptyNew.error());
        assertEquals(1, emptyNew.occurrences());
        assertEquals("Hello ", Files.readString(file));

        // An empty oldString would make the occurrence counter loop forever.
        EditResult emptyOld = fs.edit(rt, file.toString(), "", "x", false);
        assertFalse(emptyOld.isSuccess());
        assertEquals("Hello ", Files.readString(file), "file must be untouched");
    }

    @Test
    void sandboxed_rejectsAbsolutePathOutsideRoot(@TempDir Path workspace, @TempDir Path other)
            throws IOException {
        Path outsideFile = other.resolve("secret.txt");
        Files.writeString(outsideFile, "leaked", StandardCharsets.UTF_8);

        LocalFilesystem fs = new LocalFilesystem(workspace, LocalFsMode.SANDBOXED, null, 10, null);
        ReadResult r = fs.read(RuntimeContext.empty(), outsideFile.toString(), 0, 0);
        assertFalse(r.isSuccess());
        assertNotNull(r.error());
        // SANDBOXED resolves all paths under workspace; the absolute path becomes a non-existent
        // relative under the root.
        assertTrue(r.error().toLowerCase().contains("not found"));
    }

    @Test
    void rooted_acceptsAbsolutePathUnderPolicyRoot(@TempDir Path workspace, @TempDir Path project)
            throws IOException {
        Path projectFile = project.resolve("AGENTS.md");
        Files.writeString(projectFile, "hello", StandardCharsets.UTF_8);

        PathPolicy policy = PathPolicy.of(project, workspace);
        LocalFilesystem fs = new LocalFilesystem(workspace, LocalFsMode.ROOTED, policy, 10, null);

        ReadResult r = fs.read(RuntimeContext.empty(), projectFile.toString(), 0, 0);
        assertTrue(r.isSuccess(), () -> "expected success, got: " + r.error());
        assertEquals("hello", r.fileData().content());
    }

    @Test
    void rooted_rejectsAbsolutePathOutsideAllRoots(
            @TempDir Path workspace, @TempDir Path project, @TempDir Path forbidden)
            throws IOException {
        Path outsideFile = forbidden.resolve("secret.txt");
        Files.writeString(outsideFile, "leaked", StandardCharsets.UTF_8);

        PathPolicy policy = PathPolicy.of(project, workspace);
        LocalFilesystem fs = new LocalFilesystem(workspace, LocalFsMode.ROOTED, policy, 10, null);

        Throwable t =
                org.junit.jupiter.api.Assertions.assertThrows(
                        SecurityException.class,
                        () -> fs.read(RuntimeContext.empty(), outsideFile.toString(), 0, 0));
        assertTrue(t.getMessage().contains(outsideFile.toString()));
    }

    @Test
    void unrestricted_acceptsAnyAbsolutePath(@TempDir Path workspace, @TempDir Path elsewhere)
            throws IOException {
        Path file = elsewhere.resolve("note.txt");
        Files.writeString(file, "free", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, null);

        ReadResult r = fs.read(RuntimeContext.empty(), file.toString(), 0, 0);
        assertTrue(r.isSuccess(), () -> "expected success, got: " + r.error());
        assertEquals("free", r.fileData().content());
    }

    @Test
    void rooted_workspaceItselfIsImplicitlyAllowed(@TempDir Path workspace) throws IOException {
        Path file = workspace.resolve("inside.txt");
        Files.writeString(file, "here", StandardCharsets.UTF_8);

        // Empty policy — only the cwd root is implicitly accepted.
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        ReadResult r = fs.read(RuntimeContext.empty(), file.toString(), 0, 0);
        assertTrue(r.isSuccess());
        assertEquals("here", r.fileData().content());
    }

    @Test
    void legacy_booleanConstructor_mapsTrueToSandboxed(@TempDir Path workspace, @TempDir Path other)
            throws IOException {
        Path outsideFile = other.resolve("secret.txt");
        Files.writeString(outsideFile, "leaked", StandardCharsets.UTF_8);

        LocalFilesystem fs = new LocalFilesystem(workspace, true, 10, null);
        ReadResult r = fs.read(RuntimeContext.empty(), outsideFile.toString(), 0, 0);
        assertFalse(r.isSuccess(), "SANDBOXED should refuse outside absolute path");
    }

    @Test
    void legacy_booleanConstructor_mapsFalseToUnrestricted(
            @TempDir Path workspace, @TempDir Path elsewhere) throws IOException {
        Path file = elsewhere.resolve("note.txt");
        Files.writeString(file, "free", StandardCharsets.UTF_8);

        LocalFilesystem fs = new LocalFilesystem(workspace, false, 10, null);
        ReadResult r = fs.read(RuntimeContext.empty(), file.toString(), 0, 0);
        assertTrue(r.isSuccess(), "UNRESTRICTED should accept any absolute path");
        assertEquals("free", r.fileData().content());
    }

    // ==================== Namespace + absolute path tests ====================

    private static final NamespaceFactory USER_NS = rc -> List.of("user-1");

    @Test
    void rooted_absolutePathNotCorruptedByNamespace(@TempDir Path workspace, @TempDir Path project)
            throws IOException {
        Path projectFile = project.resolve("Main.java");
        Files.writeString(projectFile, "class Main {}", StandardCharsets.UTF_8);

        PathPolicy policy = PathPolicy.of(project, workspace);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, policy, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r = fs.read(rc, projectFile.toString(), 0, 0);
        assertTrue(
                r.isSuccess(), () -> "absolute path should resolve correctly, got: " + r.error());
        assertEquals("class Main {}", r.fileData().content());
    }

    @Test
    void rooted_absolutePathLsNotCorruptedByNamespace(
            @TempDir Path workspace, @TempDir Path project) throws IOException {
        Path subDir = project.resolve("src");
        Files.createDirectories(subDir);
        Files.writeString(subDir.resolve("App.java"), "class App {}", StandardCharsets.UTF_8);

        PathPolicy policy = PathPolicy.of(project, workspace);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, policy, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        LsResult r = fs.ls(rc, subDir.toString());
        assertTrue(r.isSuccess());
        assertFalse(r.entries().isEmpty(), "ls should find files in the project directory");
    }

    @Test
    void rooted_relativePathStillNamespaced(@TempDir Path workspace) throws IOException {
        Path nsDir = workspace.resolve("user-1");
        Files.createDirectories(nsDir);
        Files.writeString(nsDir.resolve("notes.md"), "hello", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r = fs.read(rc, "notes.md", 0, 0);
        assertTrue(r.isSuccess(), () -> "relative path should be namespaced, got: " + r.error());
        assertEquals("hello", r.fileData().content());
    }

    // ==================== ROOTED mode with leading "/" paths ====================

    @Test
    void rooted_leadingSlashResolvesRelativeToWorkspace(@TempDir Path workspace)
            throws IOException {
        // Create a "skills" subdirectory in the workspace
        Path skillsDir = workspace.resolve("skills");
        Files.createDirectories(skillsDir);
        Files.writeString(skillsDir.resolve("tool.md"), "skill content", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        // "/skills" should resolve to <workspace>/skills, not host absolute path
        ReadResult r = fs.read(RuntimeContext.empty(), "/skills/tool.md", 0, 0);
        assertTrue(
                r.isSuccess(),
                () -> "leading '/' should resolve relative to workspace, got: " + r.error());
        assertEquals("skill content", r.fileData().content());
    }

    @Test
    void rooted_leadingSlashLsWorks(@TempDir Path workspace) throws IOException {
        // Create a "skills" subdirectory with files
        Path skillsDir = workspace.resolve("skills");
        Files.createDirectories(skillsDir);
        Files.writeString(skillsDir.resolve("tool1.md"), "content1", StandardCharsets.UTF_8);
        Files.writeString(skillsDir.resolve("tool2.md"), "content2", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        // "/skills" should list files in <workspace>/skills
        LsResult r = fs.ls(RuntimeContext.empty(), "/skills");
        assertTrue(r.isSuccess(), () -> "ls with leading '/' should work, got: " + r.error());
        assertFalse(r.entries().isEmpty(), "ls should find files in the skills directory");
        assertEquals(2, r.entries().size());
    }

    @Test
    void rooted_leadingSlashAloneResolvesToWorkspace(@TempDir Path workspace) throws IOException {
        Files.writeString(workspace.resolve("root.txt"), "root content", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        // "/" should resolve to workspace root
        ReadResult r = fs.read(RuntimeContext.empty(), "/root.txt", 0, 0);
        assertTrue(r.isSuccess(), () -> "'/' should resolve to workspace root, got: " + r.error());
        assertEquals("root content", r.fileData().content());
    }

    @Test
    void rooted_leadingSlashSharedDirRejectedWithNamespace(@TempDir Path workspace) {
        // With the namespace boundary active, the leading-slash virtual form ("/skills/tool.md"
        // → <workspace>/skills/...) must not reach a directory outside the own namespace either.
        // Shared content is reachable via workspace-relative paths, which the overlay resolves
        // against the read-only project layer.
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        assertThrows(SecurityException.class, () -> fs.read(rc, "/skills/tool.md", 0, 0));
    }

    @Test
    void rooted_namespaceBlocksAbsolutePathIntoSiblingNamespace(
            @TempDir Path workspace, @TempDir Path project) throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Path siblingFile = workspace.resolve("user-2/MEMORY.md");
        Files.createDirectories(siblingFile.getParent());
        Files.writeString(siblingFile, "user-2 private memory", StandardCharsets.UTF_8);

        PathPolicy policy = PathPolicy.of(project, workspace);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, policy, 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        Throwable t =
                assertThrows(
                        SecurityException.class,
                        () -> fs.read(rc, siblingFile.toAbsolutePath().toString(), 0, 0));
        assertTrue(
                t.getMessage().contains("outside the isolated namespace"),
                () -> "expected namespace-boundary error, got: " + t.getMessage());
    }

    @Test
    void rooted_namespaceAllowsAbsolutePathWithinOwnNamespace(@TempDir Path workspace)
            throws IOException {
        Path ownFile = workspace.resolve("user-1/notes.md");
        Files.createDirectories(ownFile.getParent());
        Files.writeString(ownFile, "my notes", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r = fs.read(rc, ownFile.toAbsolutePath().toString(), 0, 0);
        assertTrue(
                r.isSuccess(), () -> "own-namespace absolute path should pass, got: " + r.error());
        assertEquals("my notes", r.fileData().content());
    }

    @Test
    void rooted_namespaceBlocksWorkspaceRootAbsoluteAccess(@TempDir Path workspace)
            throws IOException {
        Files.writeString(workspace.resolve("shared.txt"), "shared", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        assertThrows(
                SecurityException.class, () -> fs.ls(rc, workspace.toAbsolutePath().toString()));
    }

    @Test
    void rooted_namespaceBoundaryOffByDefault(@TempDir Path workspace) throws IOException {
        // Direct LocalFilesystem users keep the legacy behaviour; the boundary is opt-in via
        // namespaceBoundary(true) (LocalFilesystemSpec enables it for the workspace layer).
        Path siblingFile = workspace.resolve("user-2/MEMORY.md");
        Files.createDirectories(siblingFile.getParent());
        Files.writeString(siblingFile, "user-2 private memory", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r = fs.read(rc, siblingFile.toAbsolutePath().toString(), 0, 0);
        assertTrue(
                r.isSuccess(),
                () -> "without the boundary the legacy behaviour holds: " + r.error());
    }

    @Test
    void rooted_namespaceBoundaryNoopWithoutActiveNamespace(@TempDir Path workspace)
            throws IOException {
        // With no namespace resolved for the call (AGENT/GLOBAL scope or missing identifiers)
        // the boundary is a no-op, even when enabled. The factory mirrors IsolationScope.USER,
        // which derives the namespace from the RuntimeContext and yields nothing (null) when
        // the identifier is absent.
        NamespaceFactory contextDerivedNs =
                rc -> {
                    String uid = rc == null ? null : rc.getUserId();
                    return (uid == null || uid.isBlank()) ? null : List.of(uid);
                };
        Path file = workspace.resolve("shared.txt");
        Files.writeString(file, "shared", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(
                                workspace,
                                LocalFsMode.ROOTED,
                                PathPolicy.empty(),
                                10,
                                contextDerivedNs)
                        .namespaceBoundary(true);

        ReadResult r = fs.read(RuntimeContext.empty(), file.toAbsolutePath().toString(), 0, 0);
        assertTrue(
                r.isSuccess(), () -> "no active namespace should keep access open: " + r.error());
    }

    @Test
    void rooted_namespaceBoundaryNoopWithoutNamespaceFactory(@TempDir Path workspace)
            throws IOException {
        // Boundary enabled but no namespace factory configured — nothing to enforce.
        Path file = workspace.resolve("shared.txt");
        Files.writeString(file, "shared", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null)
                        .namespaceBoundary(true);

        ReadResult r = fs.read(RuntimeContext.empty(), file.toAbsolutePath().toString(), 0, 0);
        assertTrue(r.isSuccess(), () -> "no factory should keep access open: " + r.error());
    }

    @Test
    void rooted_symlinkIntoSiblingNamespaceRejected(@TempDir Path workspace) throws IOException {
        // A link planted inside the own namespace must not become an escape hatch: the boundary
        // check compares the physical location, so every route through the link — absolute,
        // namespace-prefixed relative, and leading-slash virtual — is rejected.
        assumeTrue(symlinksSupported(workspace), "symlink creation not supported on this platform");
        Files.createDirectories(workspace.resolve("user-1"));
        Path sibling = workspace.resolve("user-2/MEMORY.md");
        Files.createDirectories(sibling.getParent());
        Files.writeString(sibling, "user-2 private memory", StandardCharsets.UTF_8);
        Files.createSymbolicLink(workspace.resolve("user-1/link"), Path.of("../user-2"));

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        String throughLink = workspace.resolve("user-1/link/MEMORY.md").toAbsolutePath().toString();
        assertThrows(SecurityException.class, () -> fs.read(rc, throughLink, 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(rc, "link/MEMORY.md", 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(rc, "/user-1/link/MEMORY.md", 0, 0));
    }

    @Test
    void rooted_symlinkOutsideWorkspaceRejected(@TempDir Path workspace, @TempDir Path outside)
            throws IOException {
        assumeTrue(symlinksSupported(workspace), "symlink creation not supported on this platform");
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "host secret", StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("user-1"));
        Files.createSymbolicLink(workspace.resolve("user-1/escape"), outside);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        String throughLink =
                workspace.resolve("user-1/escape/secret.txt").toAbsolutePath().toString();
        assertThrows(SecurityException.class, () -> fs.read(rc, throughLink, 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(rc, "escape/secret.txt", 0, 0));
    }

    @Test
    void rooted_brokenSymlinkToSiblingRejected(@TempDir Path workspace) throws IOException {
        // The link target does not exist yet, so real-path resolution alone cannot place it:
        // the fallback follows the link lexically and compares the eventual target location.
        assumeTrue(symlinksSupported(workspace), "symlink creation not supported on this platform");
        Files.createDirectories(workspace.resolve("user-1"));
        Files.createSymbolicLink(workspace.resolve("user-1/link"), Path.of("../user-2/secret.md"));

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        String throughLink = workspace.resolve("user-1/link").toAbsolutePath().toString();
        assertThrows(SecurityException.class, () -> fs.read(rc, throughLink, 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(rc, "link", 0, 0));
    }

    @Test
    void rooted_symlinkWithinOwnNamespaceAllowed(@TempDir Path workspace) throws IOException {
        // Links that stay inside the own namespace keep working — no false positive from the
        // physical resolution.
        assumeTrue(symlinksSupported(workspace), "symlink creation not supported on this platform");
        Path real = workspace.resolve("user-1/real/notes.md");
        Files.createDirectories(real.getParent());
        Files.writeString(real, "my notes", StandardCharsets.UTF_8);
        Files.createSymbolicLink(workspace.resolve("user-1/link"), Path.of("real"));

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r =
                fs.read(
                        rc,
                        workspace.resolve("user-1/link/notes.md").toAbsolutePath().toString(),
                        0,
                        0);
        assertTrue(r.isSuccess(), () -> "link within the own namespace should pass: " + r.error());
        assertEquals("my notes", r.fileData().content());

        ReadResult viaRelative = fs.read(rc, "link/notes.md", 0, 0);
        assertTrue(
                viaRelative.isSuccess(),
                () -> "relative access through the link should pass: " + viaRelative.error());
        assertEquals("my notes", viaRelative.fileData().content());
    }

    /**
     * Returns {@code true} when a symbolic link can be created inside {@code dir}: Windows
     * runners and some CI sandboxes lack the privilege, and the affected tests skip then.
     */
    private static boolean symlinksSupported(Path dir) {
        try {
            Path probe = dir.resolve("symlink-probe-" + System.nanoTime());
            Files.createSymbolicLink(probe, Path.of("probe-target"));
            Files.deleteIfExists(probe);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    @Test
    void rooted_relativeAccessIntoNotYetCreatedWorkspaceRootFailsGracefully(@TempDir Path temp) {
        // The workspace root and namespace dir may not exist yet when shared-content lookups
        // run before first use. Resolution must degrade to "not found", not trip the namespace
        // check: the nearest existing ancestor then lies above the workspace root, and path
        // aliases (Windows 8.3 short names, macOS /var -> /private/var) would otherwise make
        // the two sides of the comparison disagree.
        Path workspace = temp.resolve("agents/main/workspace");
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult r = fs.read(rc, "notes.md", 0, 0);
        assertFalse(r.isSuccess(), () -> "expected a graceful failure, got: " + r);
        assertTrue(
                r.error().toLowerCase().contains("not found"),
                () -> "expected not-found, got: " + r.error());

        GlobResult g = fs.glob(rc, "*.md", "knowledge");
        assertTrue(g.isSuccess(), () -> "glob should degrade to an empty result: " + g.error());
        assertTrue(g.matches().isEmpty(), () -> "expected no matches, got: " + g.matches());
    }

    @Test
    void rooted_symlinkedNamespaceDirectoryRejected(@TempDir Path workspace) throws IOException {
        // Namespace directories are framework-managed and never links: one swapped in for the
        // own-namespace directory must fail closed instead of re-anchoring the boundary to its
        // target (which would accept cross-namespace access).
        assumeTrue(symlinksSupported(workspace), "symlink creation not supported on this platform");
        Path sibling = workspace.resolve("user-2/MEMORY.md");
        Files.createDirectories(sibling.getParent());
        Files.writeString(sibling, "user-2 private memory", StandardCharsets.UTF_8);
        Files.createSymbolicLink(workspace.resolve("user-1"), Path.of("user-2"));

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        String throughNsRoot = workspace.resolve("user-1/MEMORY.md").toAbsolutePath().toString();
        assertThrows(SecurityException.class, () -> fs.read(rc, throughNsRoot, 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(rc, "MEMORY.md", 0, 0));
    }

    @Test
    void rooted_symlinkedWorkspaceAliasTolerated(@TempDir Path temp) throws IOException {
        // The workspace root may be reached through a path alias (macOS /var -> /private/var,
        // Windows 8.3 short names): the boundary normalizes both sides instead of rejecting
        // legitimate own-namespace access. Only namespace directories themselves are guarded.
        assumeTrue(symlinksSupported(temp), "symlink creation not supported on this platform");
        Path real = temp.resolve("real-workspace");
        Files.createDirectories(real.resolve("user-1"));
        Files.writeString(real.resolve("user-1/notes.md"), "my notes", StandardCharsets.UTF_8);
        Files.createSymbolicLink(temp.resolve("alias-workspace"), real.getFileName());

        LocalFilesystem fs =
                new LocalFilesystem(
                                temp.resolve("alias-workspace"),
                                LocalFsMode.ROOTED,
                                PathPolicy.empty(),
                                10,
                                USER_NS)
                        .namespaceBoundary(true);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        ReadResult viaRelative = fs.read(rc, "notes.md", 0, 0);
        assertTrue(
                viaRelative.isSuccess(),
                () ->
                        "relative access through an aliased root should pass: "
                                + viaRelative.error());
        assertEquals("my notes", viaRelative.fileData().content());

        ReadResult viaAbsolute =
                fs.read(rc, temp.resolve("alias-workspace/user-1/notes.md").toString(), 0, 0);
        assertTrue(
                viaAbsolute.isSuccess(),
                () ->
                        "absolute access through an aliased root should pass: "
                                + viaAbsolute.error());
        assertEquals("my notes", viaAbsolute.fileData().content());
    }

    @Test
    void rooted_leadingSlashAllowsLiteralDotDotInPathName(@TempDir Path workspace)
            throws IOException {
        Path dir = workspace.resolve("some..dir");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("note.txt"), "literal name", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        ReadResult r = fs.read(RuntimeContext.empty(), "/some..dir/note.txt", 0, 0);
        assertTrue(
                r.isSuccess(),
                () -> "literal '..' inside a path segment should be allowed, got: " + r.error());
        assertEquals("literal name", r.fileData().content());
    }

    @Test
    void rooted_leadingSlashPathTraversalRejected(@TempDir Path workspace) {
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        // Path traversal with leading "/" should be rejected
        assertThrows(
                IllegalArgumentException.class,
                () -> fs.read(RuntimeContext.empty(), "/../etc/passwd", 0, 0));
    }

    // ==================== Bug reproduction: ls silently swallows errors ====================

    @Test
    void ls_nonExistentPath_shouldReturnFail(@TempDir Path workspace) {
        LocalFilesystem fs = new LocalFilesystem(workspace);
        LsResult r = fs.ls(RuntimeContext.empty(), "/this/path/does/not/exist");
        assertFalse(r.isSuccess(), "ls on non-existent path should fail");
    }

    @Test
    void ls_filePath_shouldReturnFail(@TempDir Path workspace) throws IOException {
        Path file = workspace.resolve("foo.txt");
        Files.writeString(file, "content");
        LocalFilesystem fs = new LocalFilesystem(workspace);
        LsResult r = fs.ls(RuntimeContext.empty(), file.toAbsolutePath().toString());
        assertFalse(r.isSuccess(), "ls on a file path should fail");
    }

    @Test
    void rooted_relativePathTraversalRejected(@TempDir Path base) throws IOException {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path outsideFile = base.resolve("secret.txt");
        Files.writeString(outsideFile, "secret", StandardCharsets.UTF_8);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        assertThrows(
                IllegalArgumentException.class,
                () -> fs.read(RuntimeContext.empty(), "../secret.txt", 0, 0));
    }

    @Test
    void rooted_relativeUploadTraversalRejected(@TempDir Path base) throws IOException {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path escaped = base.resolve("escape.txt");
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        var responses =
                fs.uploadFiles(
                        RuntimeContext.empty(),
                        List.of(
                                Map.entry(
                                        "../escape.txt",
                                        "escape".getBytes(StandardCharsets.UTF_8))));

        assertEquals(1, responses.size());
        assertFalse(responses.get(0).isSuccess());
        assertEquals("permission_denied", responses.get(0).error());
        assertFalse(Files.exists(escaped));
    }

    @Test
    void rooted_relativeTraversalCannotEscapeUserNamespace(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Files.createDirectories(workspace.resolve("user-2"));
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        var responses =
                fs.uploadFiles(
                        rc,
                        List.of(
                                Map.entry(
                                        "../user-2/escape.txt",
                                        "escape".getBytes(StandardCharsets.UTF_8))));

        assertEquals(1, responses.size());
        assertFalse(responses.get(0).isSuccess());
        assertFalse(Files.exists(workspace.resolve("user-2/escape.txt")));
    }

    @Test
    void rooted_literalDoubleDotInRelativeSegmentAllowed(@TempDir Path workspace)
            throws IOException {
        Path file = workspace.resolve("some..dir/note.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "literal name", StandardCharsets.UTF_8);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);

        ReadResult result = fs.read(RuntimeContext.empty(), "some..dir/note.txt", 0, 0);

        assertTrue(result.isSuccess());
        assertEquals("literal name", result.fileData().content());
    }

    // ==================== UNRESTRICTED relative anchor containment (#3378) ====================

    @Test
    void unrestricted_namespaced_lsDotDotCannotEscapeUserNamespace(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Files.writeString(workspace.resolve("user-1/own.txt"), "own", StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("user-2"));
        Files.writeString(workspace.resolve("user-2/secret.txt"), "secret", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        assertThrows(SecurityException.class, () -> fs.ls(rc, ".."));
        assertThrows(SecurityException.class, () -> fs.ls(rc, "../user-2"));
        assertThrows(SecurityException.class, () -> fs.ls(rc, "sub/../../user-2"));
    }

    @Test
    void unrestricted_namespaced_globDotDotCannotEscapeUserNamespace(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Files.writeString(workspace.resolve("user-1/own.txt"), "own", StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("user-2"));
        Files.writeString(workspace.resolve("user-2/secret.txt"), "secret", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        assertThrows(SecurityException.class, () -> fs.glob(rc, "**", ".."));
        assertThrows(SecurityException.class, () -> fs.glob(rc, "**", "../user-2"));
    }

    @Test
    void unrestricted_namespaced_grepAndContentOpsCannotEscapeUserNamespace(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Files.writeString(workspace.resolve("user-1/own.txt"), "own", StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("user-2"));
        Files.writeString(
                workspace.resolve("user-2/secret.txt"), "sibling-secret", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        GrepResult grepParent = fs.grep(rc, "sibling-secret", "..", null);
        assertTrue(grepParent.isSuccess());
        assertTrue(grepParent.matches().isEmpty(), "grep('..') must not match sibling namespace");

        GrepResult grepSibling = fs.grep(rc, "sibling-secret", "../user-2", null);
        assertTrue(grepSibling.isSuccess());
        assertTrue(
                grepSibling.matches().isEmpty(),
                "grep('../user-2') must not match sibling namespace");

        assertThrows(SecurityException.class, () -> fs.read(rc, "../user-2/secret.txt", 0, 10));
        assertThrows(
                SecurityException.class, () -> fs.write(rc, "../user-2/injected.txt", "payload"));
        var uploads =
                fs.uploadFiles(
                        rc,
                        List.of(
                                Map.entry(
                                        "../user-2/uploaded.txt",
                                        "payload".getBytes(StandardCharsets.UTF_8))));
        assertFalse(uploads.get(0).isSuccess());
        assertEquals("permission_denied", uploads.get(0).error());
        assertFalse(Files.exists(workspace.resolve("user-2/uploaded.txt")));
    }

    @Test
    void unrestricted_namespaced_dotSlashAndSubDotDotStayInNamespace(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1/sub"));
        Files.writeString(workspace.resolve("user-1/own.txt"), "own", StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("user-2"));
        Files.writeString(workspace.resolve("user-2/secret.txt"), "secret", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        LsResult dotSlash = fs.ls(rc, "./");
        assertTrue(dotSlash.isSuccess(), () -> "ls('./') failed: " + dotSlash.error());
        assertTrue(dotSlash.entries().stream().anyMatch(e -> e.path().contains("own.txt")));
        assertFalse(dotSlash.entries().stream().anyMatch(e -> e.path().contains("user-2")));

        LsResult subDotDot = fs.ls(rc, "sub/..");
        assertTrue(subDotDot.isSuccess(), () -> "ls('sub/..') failed: " + subDotDot.error());
        assertTrue(subDotDot.entries().stream().anyMatch(e -> e.path().contains("own.txt")));
        assertFalse(subDotDot.entries().stream().anyMatch(e -> e.path().contains("user-2")));

        GlobResult globSubDotDot = fs.glob(rc, "*.txt", "sub/..");
        assertTrue(globSubDotDot.isSuccess());
        assertEquals(1, globSubDotDot.matches().size());
        assertTrue(globSubDotDot.matches().get(0).path().contains("own.txt"));
    }

    @Test
    void unrestricted_withoutNamespace_relativeDotDotCannotEscapeWorkspaceRoot(@TempDir Path base)
            throws IOException {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path outside = base.resolve("outside.txt");
        Files.writeString(outside, "host-file", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.UNRESTRICTED, null, 10, null);

        assertThrows(SecurityException.class, () -> fs.ls(RuntimeContext.empty(), ".."));
        assertThrows(
                SecurityException.class,
                () -> fs.read(RuntimeContext.empty(), "../outside.txt", 0, 10));

        // Explicit absolute paths keep passing through in UNRESTRICTED mode.
        ReadResult abs =
                fs.read(RuntimeContext.empty(), outside.toAbsolutePath().toString(), 0, 10);
        assertTrue(abs.isSuccess(), () -> "absolute path should still pass: " + abs.error());
        assertEquals("host-file", abs.fileData().content());
    }

    @Test
    void rooted_grepTraversalReturnsTypedFailureInsteadOfThrowing(@TempDir Path workspace)
            throws IOException {
        Files.createDirectories(workspace.resolve("user-1"));
        Files.createDirectories(workspace.resolve("user-2"));
        Files.writeString(workspace.resolve("user-2/secret.txt"), "secret", StandardCharsets.UTF_8);

        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, USER_NS);
        RuntimeContext rc = RuntimeContext.builder().userId("user-1").build();

        GrepResult result = fs.grep(rc, "secret", "..", null);
        assertFalse(result.isSuccess(), "ROOTED grep('..') should return typed failure");
        assertNotNull(result.error());
    }
}
