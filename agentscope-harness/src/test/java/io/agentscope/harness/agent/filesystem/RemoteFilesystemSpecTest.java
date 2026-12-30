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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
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
    void sharedPrefixWithoutTrailingSlashStillRoutesDirectoryChildren() {
        var store = new InMemoryStore();
        var fs =
                (CompositeFilesystem)
                        new RemoteFilesystemSpec(store)
                                .addSharedPrefix("scratch")
                                .toFilesystem(workspace, "agent-a", null);
        var rc = RuntimeContext.builder().userId("user-a").build();

        assertTrue(fs.write(rc, "scratch/a.md", "scratch file").isSuccess());
        assertFalse(fs.filesystemFor("scratch/a.md") == fs.getDefaultBackend());
        assertEquals(
                "scratch file",
                store.get(List.of("agents", "agent-a", "users", "user-a", "scratch"), "/a.md")
                        .value()
                        .get("content"));
    }

    @Test
    void customFilePrefixKeepsItsExistingKeyAndRoutesChildren() {
        var store = new InMemoryStore();
        var namespace = List.of("agents", "agent-a", "users", "user-a", "README.md");
        store.put(namespace, "/README.md", Map.of("content", "existing readme"));
        var spec = new RemoteFilesystemSpec(store).addSharedPrefix("README.md");
        var fs = spec.toFilesystem(workspace, "agent-a", null);
        var rc = RuntimeContext.builder().userId("user-a").build();

        var read = fs.read(rc, "README.md", 0, 0);

        assertTrue(read.isSuccess(), read::error);
        assertEquals("existing readme", read.fileData().content());
        assertTrue(fs.write(rc, "README.md/child.md", "child").isSuccess());
        assertEquals("child", store.get(namespace, "/child.md").value().get("content"));
    }

    @Test
    void extraPrefixesCannotReplaceBuiltInNamespaces() {
        var store = new InMemoryStore();
        var spec = new RemoteFilesystemSpec(store);
        for (String prefix :
                List.of(
                        "agents/agent-a/sessions",
                        "agents/agent-a/sessions/",
                        "agents/agent-a/tasks",
                        "agents/agent-a/tasks/",
                        "AGENTS.md",
                        "AGENTS.md/",
                        "MEMORY.md/",
                        "tools.json/")) {
            spec.addSharedPrefix(prefix);
        }
        var rc = RuntimeContext.builder().userId("user-a").build();
        var fs = spec.toFilesystem(workspace, "agent-a", null);
        for (String segment : List.of("sessions", "tasks")) {
            var namespace = List.of("agents", "agent-a", "users", "user-a", segment);
            store.put(namespace, "/existing.md", Map.of("content", segment));

            var read = fs.read(rc, "agents/agent-a/" + segment + "/existing.md", 0, 0);

            assertTrue(read.isSuccess(), read::error);
            assertEquals(segment, read.fileData().content());
        }
        for (String name : List.of("AGENTS.md", "MEMORY.md", "tools.json")) {
            store.put(
                    List.of("agents", "agent-a", "users", "user-a", "root"),
                    "/" + name,
                    Map.of("content", name));
            var read = fs.read(rc, name, 0, 0);
            assertTrue(read.isSuccess(), read::error);
            assertEquals(name, read.fileData().content());
            assertFalse(fs.exists(rc, name + "/child.md"));
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void legacyIndexCannotOverrideStoreListings() {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem remote = new RemoteFilesystem(store);
        RemoteFilesystemSpec spec = new RemoteFilesystemSpec(store);
        NamespaceFactory localNs = rc -> List.of("local-user");
        assertTrue(remote.write(RT, "/memory/store-only.md", "content").isSuccess());
        assertTrue(
                spec.toFilesystem(workspace, "agent-a", localNs)
                        .write(RT, "memory/store-only.md", "content")
                        .isSuccess());

        try (WorkspaceIndex index = WorkspaceIndex.open(workspace)) {
            assertNotNull(index);
            index.upsert("memory/stale.md", 1, null);
            assertEquals(List.of("memory/stale.md"), index.listByPrefix("memory/"));

            assertSame(remote, remote.withIndex(index));
            assertEquals(
                    List.of("/memory/store-only.md"),
                    remote.ls(RT, "memory").entries().stream().map(FileInfo::path).toList());

            assertSame(spec, spec.workspaceIndex(index));
            AbstractFilesystem composite = spec.toFilesystem(workspace, "agent-a", localNs);
            assertEquals(
                    List.of("memory/store-only.md"),
                    composite.ls(RT, "memory").entries().stream().map(FileInfo::path).toList());
        }
    }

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
    void defaultLocalModeRemainsUnrestrictedForBackwardCompatibility() throws Exception {
        InMemoryStore store = new InMemoryStore();
        Path workspaceRoot = Files.createDirectories(workspace.resolve("workspace"));
        Path hostFile = Files.writeString(workspace.resolve("host.txt"), "host");
        RemoteFilesystemSpec spec = new RemoteFilesystemSpec(store);
        AbstractFilesystem fs =
                spec.toFilesystem(workspaceRoot, "agent-a", rc -> List.of("local-user"));

        assertEquals(LocalFsMode.UNRESTRICTED, spec.getLocalMode());
        ReadResult read = fs.read(RT, hostFile.toString(), 0, 0);
        assertTrue(read.isSuccess(), read::error);
        assertEquals("host", read.fileData().content());
    }

    @Test
    void rootedLocalModeKeepsReadWriteAndEditInsideCallerNamespace() throws Exception {
        InMemoryStore store = new InMemoryStore();
        Path workspaceRoot = Files.createDirectories(workspace.resolve("workspace"));
        Path secret = Files.writeString(workspace.resolve("secret.txt"), "top secret");
        Path sibling =
                Files.createDirectories(workspaceRoot.resolve("other-user")).resolve("private.txt");
        Files.writeString(sibling, "private");
        AbstractFilesystem fs =
                new RemoteFilesystemSpec(store)
                        .localMode(LocalFsMode.ROOTED)
                        .toFilesystem(workspaceRoot, "agent-a", rc -> List.of("local-user"));

        assertThrows(SecurityException.class, () -> fs.read(RT, secret.toString(), 0, 0));
        assertThrows(SecurityException.class, () -> fs.write(RT, secret.toString(), "pwned"));
        assertThrows(
                SecurityException.class, () -> fs.edit(RT, secret.toString(), "top", "no", false));
        assertThrows(IllegalArgumentException.class, () -> fs.read(RT, "../secret.txt", 0, 0));
        assertThrows(SecurityException.class, () -> fs.read(RT, sibling.toString(), 0, 0));

        assertTrue(fs.write(RT, "notes.md", "inside").isSuccess());
        ReadResult read = fs.read(RT, "notes.md", 0, 0);
        assertTrue(read.isSuccess(), read::error);
        assertEquals("inside", read.fileData().content());
        assertTrue(Files.isRegularFile(workspaceRoot.resolve("local-user/notes.md")));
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
}
