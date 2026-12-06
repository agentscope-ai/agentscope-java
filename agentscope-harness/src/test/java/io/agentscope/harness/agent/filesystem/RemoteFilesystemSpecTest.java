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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteFilesystemSpecTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    @TempDir Path workspace;

    @Test
    void routesSharedPathsToStoreAndOthersToLocal() throws Exception {
        InMemoryStore store = new InMemoryStore();
        NamespaceFactory localNs = rc -> List.of("local-user");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .anonymousUserId("anon")
                        .toFilesystem(workspace, "agent-a", localNs);

        fs.uploadFiles(
                RT,
                List.of(
                        java.util.Map.entry(
                                "MEMORY.md", "hello".getBytes(StandardCharsets.UTF_8))));
        assertNotNull(
                store.get(List.of("agents", "agent-a", "users", "anon", "root"), "/MEMORY.md"));

        fs.uploadFiles(
                RT,
                List.of(
                        java.util.Map.entry(
                                "docs/notes.md", "local".getBytes(StandardCharsets.UTF_8))));
        assertTrue(Files.isRegularFile(workspace.resolve("local-user/docs/notes.md")));
    }

    @Test
    void resolvesNamespaceByRuntimeUserId() {
        InMemoryStore store = new InMemoryStore();

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store).toFilesystem(workspace, "agent-a", rc -> List.of());

        RuntimeContext rcUser1 = RuntimeContext.builder().userId("user-1").sessionId(null).build();
        fs.uploadFiles(
                rcUser1,
                List.of(java.util.Map.entry("MEMORY.md", "v1".getBytes(StandardCharsets.UTF_8))));
        assertNotNull(
                store.get(List.of("agents", "agent-a", "users", "user-1", "root"), "/MEMORY.md"));
    }

    /**
     * Mode 1 invariant: the composite filesystem produced by {@link RemoteFilesystemSpec} is
     * <b>not</b> a sandbox filesystem, so the agent builder will not register the shell execute
     * tool in this mode.
     */
    @Test
    void compositeModeIsNotASandboxFilesystem() {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store).toFilesystem(workspace, "agent-a", rc -> List.of());

        assertFalse(
                fs instanceof AbstractSandboxFilesystem,
                "Composite (non-sandbox) filesystem must NOT be an AbstractSandboxFilesystem"
                        + " — shell execution should be unavailable in Mode 1");
        assertTrue(fs instanceof CompositeFilesystem);
    }

    // ==================== Bug reproduction: host/app read-write asymmetry (#3245)
    // ====================

    @Test
    void sharedLocalWorkspaceSeesHostWrittenFiles() throws Exception {
        InMemoryStore store = new InMemoryStore();
        NamespaceFactory localNs = rc -> List.of("local-user");

        // The host application writes to the workspace root with plain java.nio; with the
        // default namespaced backend these files were invisible to read_file/list_files.
        Path uploaded = workspace.resolve("uploads/ff17dbe6/result.md");
        Files.createDirectories(uploaded.getParent());
        Files.writeString(uploaded, "host content");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .sharedLocalWorkspace(true)
                        .toFilesystem(workspace, "agent-a", localNs);

        ReadResult read = fs.read(RT, "uploads/ff17dbe6/result.md", 0, 0);
        assertTrue(read.isSuccess(), () -> "host-written file must be readable: " + read.error());
        assertTrue(read.fileData().content().contains("host content"));

        LsResult ls = fs.ls(RT, "uploads/ff17dbe6");
        assertTrue(ls.isSuccess(), () -> "uploads dir must be listable: " + ls.error());

        // Agent writes land where the host expects them — no {userId}/ prefix directory.
        assertTrue(fs.write(RT, "out/agent.md", "from agent").isSuccess());
        assertTrue(Files.isRegularFile(workspace.resolve("out/agent.md")));
        assertFalse(Files.exists(workspace.resolve("local-user")));
    }

    @Test
    void sharedLocalWorkspaceBlocksTraversal() {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .sharedLocalWorkspace(true)
                        .toFilesystem(workspace, "agent-a", rc -> List.of());

        assertThrows(SecurityException.class, () -> fs.read(RT, "../secrets.txt", 0, 0));
    }

    @Test
    void sharedRoutesKeepStoreNamespaceWithSharedLocalWorkspace() {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .sharedLocalWorkspace(true)
                        .toFilesystem(workspace, "agent-a", rc -> List.of());

        RuntimeContext rcUser1 = RuntimeContext.builder().userId("user-1").build();
        fs.uploadFiles(
                rcUser1, List.of(Map.entry("MEMORY.md", "v1".getBytes(StandardCharsets.UTF_8))));

        assertNotNull(
                store.get(List.of("agents", "agent-a", "users", "user-1", "root"), "/MEMORY.md"),
                "shared routes must keep their per-user store namespaces");
    }

    // ------------------------------------------------- configurable default backend (#2689)

    @Test
    void defaultsToUnrestrictedSoAbsoluteHostPathsStillResolve(@TempDir Path outside)
            throws Exception {
        Path secret = outside.resolve("notes.md");
        Files.writeString(secret, "outside content");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .toFilesystem(workspace, "agent-a", rc -> List.of("u"));

        ReadResult read = fs.read(RT, secret.toString(), 0, 0);
        assertTrue(read.isSuccess(), () -> "default mode must stay unrestricted: " + read.error());
    }

    @Test
    void rootedModeRejectsAbsolutePathsOutsideTheAllowList(@TempDir Path outside) throws Exception {
        Files.writeString(outside.resolve("notes.md"), "outside content");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .toFilesystem(workspace, "agent-a", rc -> List.of("u"));

        assertThrows(
                SecurityException.class,
                () -> fs.read(RT, outside.resolve("notes.md").toString(), 0, 0));
    }

    @Test
    void rootedModeAllowsWorkspaceAndExtraRoots(@TempDir Path allowed, @TempDir Path denied)
            throws Exception {
        Files.writeString(allowed.resolve("allowed.md"), "allowed content");
        Files.writeString(denied.resolve("denied.md"), "denied content");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .addRoot(allowed)
                        .toFilesystem(workspace, "agent-a", rc -> List.of("u"));

        ReadResult read = fs.read(RT, allowed.resolve("allowed.md").toString(), 0, 0);
        assertTrue(read.isSuccess(), () -> "extra root must be readable: " + read.error());
        assertTrue(read.fileData().content().contains("allowed content"));

        assertTrue(fs.write(RT, "scratch.md", "from agent").isSuccess());
        assertTrue(Files.isRegularFile(workspace.resolve("u/scratch.md")));

        assertThrows(
                SecurityException.class,
                () -> fs.read(RT, denied.resolve("denied.md").toString(), 0, 0));
    }

    @Test
    void additionalRootsReplacesPreviouslyAddedRoots(@TempDir Path first, @TempDir Path second)
            throws Exception {
        Files.writeString(first.resolve("a.md"), "first");
        Files.writeString(second.resolve("b.md"), "second");

        RemoteFilesystemSpec spec =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .addRoot(first)
                        .additionalRoots(List.of(second));
        assertEquals(List.of(second), spec.getAdditionalRoots());

        AbstractFilesystem fs = spec.toFilesystem(workspace, "agent-a", rc -> List.of("u"));
        assertTrue(fs.read(RT, second.resolve("b.md").toString(), 0, 0).isSuccess());
        assertThrows(
                SecurityException.class, () -> fs.read(RT, first.resolve("a.md").toString(), 0, 0));
    }

    @Test
    void rootedModeKeepsUsersOutOfEachOthersWorkspaceNamespace() throws Exception {
        Path otherUserFile = workspace.resolve("user-2/private.md");
        Files.createDirectories(otherUserFile.getParent());
        Files.writeString(otherUserFile, "user-2 content");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .toFilesystem(
                                workspace,
                                "agent-a",
                                rc -> List.of(rc != null ? rc.getUserId() : "anon"));

        RuntimeContext user1 = RuntimeContext.builder().userId("user-1").build();
        assertThrows(SecurityException.class, () -> fs.read(user1, otherUserFile.toString(), 0, 0));
    }

    @Test
    void projectActsAsReadOnlyLowerLayerForRelativePaths(@TempDir Path project) throws Exception {
        Path source = project.resolve("some-repo/Foo.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Foo {}");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .project(project)
                        .toFilesystem(workspace, "agent-a", rc -> List.of("u"));

        // Without a lower layer this relative path silently failed to resolve.
        ReadResult read = fs.read(RT, "some-repo/Foo.java", 0, 0);
        assertTrue(read.isSuccess(), () -> "project file must be readable: " + read.error());
        assertTrue(read.fileData().content().contains("class Foo {}"));

        // The project root is on the ROOTED allow-list too.
        assertTrue(fs.read(RT, source.toString(), 0, 0).isSuccess());

        // Writes stay in the workspace: copy-on-write, the project is never modified.
        assertTrue(fs.write(RT, "some-repo/Foo.java", "class Foo { int x; }").isSuccess());
        assertEquals("class Foo {}", Files.readString(source));
        assertTrue(fs.read(RT, "some-repo/Foo.java", 0, 0).fileData().content().contains("int x;"));
    }

    @Test
    void projectDoesNotExposeAWorkspaceNestedInsideIt(@TempDir Path project) throws Exception {
        Path nestedWorkspace = project.resolve("workspace");
        Files.createDirectories(nestedWorkspace.resolve("user-2"));
        Files.writeString(nestedWorkspace.resolve("user-2/private.md"), "user-2 content");
        Files.writeString(project.resolve("README.md"), "project readme");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .project(project)
                        .toFilesystem(
                                nestedWorkspace,
                                "agent-a",
                                rc -> List.of(rc != null ? rc.getUserId() : "anon"));

        RuntimeContext user1 = RuntimeContext.builder().userId("user-1").build();
        assertTrue(fs.read(user1, "README.md", 0, 0).isSuccess());
        assertFalse(
                fs.read(user1, "workspace/user-2/private.md", 0, 0).isSuccess(),
                "a workspace nested in the project must stay hidden from the lower layer");
    }

    @Test
    void sharedRoutesAreUnaffectedByModeAndProject(@TempDir Path project) throws Exception {
        Files.createDirectories(project.resolve("memory"));
        Files.writeString(project.resolve("memory/leak.md"), "project memory");

        AbstractFilesystem fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .mode(LocalFsMode.ROOTED)
                        .project(project)
                        .toFilesystem(workspace, "agent-a", rc -> List.of("u"));

        // memory/ is a store route, so the project copy must not shadow it.
        assertFalse(fs.read(RT, "memory/leak.md", 0, 0).isSuccess());
    }

    @Test
    void explicitModeOverridesTheSharedLocalWorkspaceDefault(@TempDir Path outside)
            throws Exception {
        Files.writeString(outside.resolve("notes.md"), "outside content");

        AbstractFilesystem sandboxed =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .sharedLocalWorkspace(true)
                        .toFilesystem(workspace, "agent-a", rc -> List.of());
        assertThrows(SecurityException.class, () -> sandboxed.read(RT, "../secrets.txt", 0, 0));

        AbstractFilesystem unrestricted =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .sharedLocalWorkspace(true)
                        .mode(LocalFsMode.UNRESTRICTED)
                        .toFilesystem(workspace, "agent-a", rc -> List.of());
        assertTrue(unrestricted.read(RT, outside.resolve("notes.md").toString(), 0, 0).isSuccess());
    }

    @Test
    void modeIsNullUntilSetAndRemembersWhatWasConfigured() {
        RemoteFilesystemSpec spec = new RemoteFilesystemSpec(new InMemoryStore());
        assertNull(spec.getMode());
        assertNull(spec.getProject());
        assertEquals(List.of(), spec.getAdditionalRoots());

        spec.mode(LocalFsMode.ROOTED).project(workspace).addRoot(null);
        assertEquals(LocalFsMode.ROOTED, spec.getMode());
        assertEquals(workspace, spec.getProject());
        assertEquals(List.of(), spec.getAdditionalRoots(), "null roots are ignored");
    }
}
