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
package io.agentscope.extensions.sandbox.applecontainer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSnapshotSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Run with {@code -Dapplecontainer.it=true} after {@code container system start}. */
@EnabledIfSystemProperty(named = "applecontainer.it", matches = "true")
@EnabledOnOs(
        value = OS.MAC,
        architectures = {"aarch64", "arm64"})
class AppleContainerSandboxIntegrationTest {

    @BeforeAll
    static void requireAppleContainer() throws InterruptedException {
        assumeTrue(Integer.parseInt(System.getProperty("os.version").split("\\.")[0]) >= 26);
        try {
            Process probe =
                    new ProcessBuilder(
                                    "container",
                                    "list",
                                    "--quiet",
                                    "--label",
                                    "io.agentscope.session=probe")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
            try {
                assumeTrue(
                        probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0,
                        "Requires Apple Container CLI 1.8.0+ and a running container service");
            } finally {
                probe.destroyForcibly();
            }
        } catch (IOException e) {
            assumeTrue(false, "Apple Container CLI unavailable: " + e.getMessage());
        }
    }

    @Test
    void executesInWorkspaceAndRemainsUsableAfterTimeout() throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        AppleContainerSandboxClientOptions options = new AppleContainerSandboxClientOptions();
        try (Sandbox sandbox = client.create(new WorkspaceSpec(), null, options)) {
            sandbox.start();
            SandboxException.ExecException failure =
                    assertThrows(
                            SandboxException.ExecException.class,
                            () -> sandbox.exec(null, "pwd; printf error >&2; exit 7", 10));
            assertEquals(7, failure.getExitCode());
            assertEquals("/workspace", failure.getStdout().strip());
            assertTrue(failure.getStderr().contains("error"));
            assertThrows(
                    SandboxException.ExecTimeoutException.class,
                    () -> sandbox.exec(null, "sleep 30 & echo $! > child.pid; wait", 1));
            assertTrue(
                    sandbox.exec(
                                    null,
                                    "test -s child.pid && ! kill -0 $(cat child.pid) 2>/dev/null",
                                    10)
                            .ok());
            assertEquals("ok", sandbox.exec(null, "printf ok", 10).stdout());
        }
    }

    @Test
    void interruptedClosePersistsWorkspaceAndPreservesInterrupt(@TempDir Path snapshots)
            throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        Sandbox sandbox = client.create(null, new LocalSnapshotSpec(snapshots), null);
        boolean interrupted;
        try (sandbox) {
            sandbox.start();
            sandbox.exec(null, "printf saved > marker", 10);
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> sandbox.exec(null, "pwd", 10));
        } finally {
            interrupted = Thread.interrupted();
        }
        assertTrue(interrupted);
        assertNull(((AppleContainerSandboxState) sandbox.getState()).getContainerId());
        assertTrue(sandbox.getState().getSnapshot().isRestorable());
        try (Sandbox restored = client.resume(sandbox.getState())) {
            restored.start();
            assertEquals("saved", restored.exec(null, "cat marker", 10).stdout());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tmp", "/workspace"})
    void repeatedStartRestoresOnlyMissingWorkspaces(String tmpdir, @TempDir Path snapshots)
            throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.getEnvironment().put("TMPDIR", tmpdir);
        try (Sandbox sandbox = client.create(workspace, new LocalSnapshotSpec(snapshots), null)) {
            sandbox.start();
            sandbox.exec(null, "printf original > marker", 10);
            sandbox.stop();
            sandbox.start();
            sandbox.exec(null, "printf unsaved > marker", 10);

            sandbox.start();
            assertEquals("unsaved", sandbox.exec(null, "cat marker", 10).stdout());

            // The probe must work even when moving the workspace also removes TMPDIR.
            sandbox.exec(null, "cd / && mv /workspace /moved", 10);
            sandbox.start();
            assertEquals("original", sandbox.exec(null, "cat marker", 10).stdout());
        }
    }

    @Test
    void commandScriptsStayOutOfListingsAndSearchesWhenTmpdirIsTheWorkspace() throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.getEnvironment().put("TMPDIR", workspace.getRoot());
        try (Sandbox sandbox = client.create(workspace, null, null)) {
            sandbox.start();
            SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
            RuntimeContext call = userManagedCall(sandbox);
            var listing = filesystem.ls(call, ".");
            assertTrue(listing.isSuccess(), listing.error());
            assertTrue(listing.entries().isEmpty());
            var search = filesystem.grep(call, "only-in-the-command", ".", null);
            assertTrue(search.isSuccess(), search.error());
            assertTrue(search.matches().isEmpty());
        }
    }

    @Test
    void harnessProjectsFilesAndTransfersBytesUnderCustomRoot(@TempDir Path host) throws Exception {
        Files.writeString(host.resolve("AGENTS.md"), "projected");
        SandboxContext context =
                new AppleContainerFilesystemSpec()
                        .workspaceRoot("/work dir")
                        .toSandboxContext(host);
        AppleContainerSandboxClient client = (AppleContainerSandboxClient) context.getClient();
        try (Sandbox sandbox =
                client.create(
                        context.getWorkspaceSpec(),
                        context.getSnapshotSpec(),
                        (AppleContainerSandboxClientOptions) context.getClientOptions())) {
            sandbox.start();
            assertEquals("projected", sandbox.exec(null, "cat AGENTS.md", 10).stdout());
            SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
            RuntimeContext call = userManagedCall(sandbox);
            String path = "nested/bytes.bin";
            byte[] bytes = {0, 1, (byte) 255};
            assertTrue(
                    filesystem
                            .uploadFiles(call, List.of(Map.entry(path, bytes)))
                            .get(0)
                            .isSuccess());
            assertArrayEquals(
                    bytes, filesystem.downloadFiles(call, List.of(path)).get(0).content());
            assertFalse(filesystem.downloadFiles(call, List.of("absent")).get(0).isSuccess());
            sandbox.exec(null, "ln -s /dev/null device", 10);
            assertFalse(filesystem.downloadFiles(call, List.of("device")).get(0).isSuccess());
        }
    }

    @Test
    void transfersLargeBinaryFilesWithColonsInThePath() throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        try (Sandbox sandbox = client.create(null, null, null)) {
            sandbox.start();
            SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
            RuntimeContext call = userManagedCall(sandbox);
            byte[] bytes = new byte[512 * 1024 + 1];
            new Random(42).nextBytes(bytes);
            String path = "data/set:1/result-12:30.bin";
            var upload = filesystem.uploadFiles(call, List.of(Map.entry(path, bytes))).get(0);
            assertTrue(upload.isSuccess(), upload.error());
            assertArrayEquals(
                    bytes, filesystem.downloadFiles(call, List.of(path)).get(0).content());
        }
    }

    @Test
    void editingExecutableWithColonInPathPreservesPermissions() throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        try (Sandbox sandbox = client.create(null, null, null)) {
            sandbox.start();
            sandbox.exec(
                    null,
                    "printf '#!/bin/sh\\necho original\\n' > tool:v1 && chmod 751 tool:v1",
                    10);
            SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
            var edit =
                    filesystem.edit(
                            userManagedCall(sandbox), "tool:v1", "original", "updated", false);
            assertTrue(edit.isSuccess(), edit.error());
            assertEquals("751", sandbox.exec(null, "stat -c %a tool:v1", 10).stdout().strip());
            assertEquals("updated", sandbox.exec(null, "./tool:v1", 10).stdout().strip());
        }
    }

    @Test
    void interruptedDownloadReportsFailureAndPreservesInterrupt() throws Exception {
        AppleContainerSandboxClient client = new AppleContainerSandboxClient();
        try (Sandbox sandbox = client.create(new WorkspaceSpec(), null, null)) {
            sandbox.start();
            sandbox.exec(null, "printf data > file.txt", 10);
            SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
            RuntimeContext call = userManagedCall(sandbox);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                var download =
                        executor.submit(
                                () -> {
                                    Thread.currentThread().interrupt();
                                    var result =
                                            filesystem
                                                    .downloadFiles(call, List.of("file.txt"))
                                                    .get(0);
                                    assertTrue(Thread.currentThread().isInterrupted());
                                    assertFalse(result.isSuccess());
                                    assertNotNull(result.error());
                                });
                download.get(15, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void retainsLiveContainerThenRestoresOnlyWorkspaceFromSnapshot(@TempDir Path snapshots)
            throws Exception {
        SessionSandboxStateStore store =
                new SessionSandboxStateStore(new InMemoryAgentStateStore(), "apple-it");
        SandboxContext context =
                SandboxContext.builder()
                        .client(new AppleContainerSandboxClient())
                        .clientOptions(
                                new AppleContainerSandboxClientOptions().workspaceRoot("/project"))
                        .workspaceSpec(new WorkspaceSpec())
                        .snapshotSpec(new LocalSnapshotSpec(snapshots))
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        AtomicBoolean leased = new AtomicBoolean();
        SandboxManager manager =
                new SandboxManager(
                        context.getClient(),
                        store,
                        store.getAgentId(),
                        key -> {
                            assertEquals("session", key.getValue());
                            assertTrue(leased.compareAndSet(false, true));
                            return () -> leased.set(false);
                        });
        RuntimeContext call = RuntimeContext.builder().sessionId("session").build();
        String path = "nested dir/a 'quoted' file.bin";
        byte[] bytes = new byte[1_048_579];
        new Random(42).nextBytes(bytes);

        SandboxAcquireResult first = manager.acquire(context, call);
        AppleContainerSandbox initial = (AppleContainerSandbox) first.getSandbox();
        try {
            String id;
            try (SandboxLease ignored = first.getLease()) {
                initial.start();
                assertEquals("/project", initial.exec(call, "pwd", 10).stdout().strip());
                id = ((AppleContainerSandboxState) initial.getState()).getContainerId();
                assertNotNull(id);
                initial.uploadFile(path, bytes);
                initial.exec(call, "touch /tmp/retained", 10);
                manager.release(first);
                manager.persistState(first, context, call);
                assertTrue(leased.get());
                assertTrue(initial.getState().getSnapshot().isRestorable());
            }

            SandboxContext changedRoot =
                    new AppleContainerFilesystemSpec()
                            .workspaceRoot("/next")
                            .snapshotSpec(new LocalSnapshotSpec(snapshots))
                            .releasePolicy(SandboxReleasePolicy.RETAIN)
                            .toSandboxContext();
            // A marker outside the snapshot distinguishes live reuse from a cold restore.
            SandboxAcquireResult next = manager.acquire(changedRoot, call);
            AppleContainerSandbox retained = (AppleContainerSandbox) next.getSandbox();
            try (SandboxLease ignored = next.getLease()) {
                retained.start();
                assertEquals(
                        id, ((AppleContainerSandboxState) retained.getState()).getContainerId());
                assertTrue(retained.exec(call, "test -f /tmp/retained", 10).ok());
                assertEquals("/project", retained.exec(call, "pwd", 10).stdout().strip());
                assertArrayEquals(bytes, retained.downloadFile(path));
            } finally {
                context.getClient().delete(retained);
            }
            assertFalse(retained.isRunning());
        } finally {
            context.getClient().delete(initial);
        }

        SandboxAcquireResult cold = manager.acquire(context, call);
        try (SandboxLease ignored = cold.getLease();
                AppleContainerSandbox restored = (AppleContainerSandbox) cold.getSandbox()) {
            restored.start();
            assertTrue(restored.exec(call, "test ! -f /tmp/retained", 10).ok());
            assertArrayEquals(bytes, restored.downloadFile("/project/" + path));
        }
        assertFalse(leased.get());
    }

    private static RuntimeContext userManagedCall(Sandbox sandbox) {
        return RuntimeContext.builder()
                .put(SandboxAcquireResult.class, SandboxAcquireResult.userManaged(sandbox))
                .build();
    }
}
