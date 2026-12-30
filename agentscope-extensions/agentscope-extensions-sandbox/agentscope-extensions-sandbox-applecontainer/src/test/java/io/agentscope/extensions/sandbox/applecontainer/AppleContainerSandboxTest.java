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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AppleContainerSandboxTest {

    private final RecordingCli cli = new RecordingCli();
    private final AppleContainerSandboxClient client = new AppleContainerSandboxClient(cli);
    private final AppleContainerSandbox sandbox =
            (AppleContainerSandbox)
                    client.create(
                            new WorkspaceSpec(),
                            null,
                            new AppleContainerSandboxClientOptions().workspaceRoot("/my project"));
    private final AppleContainerSandboxState state =
            (AppleContainerSandboxState) sandbox.getState();

    @Test
    void rejectsHostEntriesAddedAfterCreationBeforeAnyCliWork(@TempDir Path host) throws Exception {
        Path destination = host.resolve("review.txt");
        state.getWorkspaceSpec().getEntries().put(destination.toString(), new FileEntry("data"));
        assertThrows(SandboxException.SandboxConfigurationException.class, sandbox::start);
        assertFalse(Files.exists(destination));
        assertTrue(cli.commands.isEmpty());
        assertNull(state.getContainerId());
        state.getWorkspaceSpec().getEntries().remove(destination.toString());
        sandbox.start();
        assertTrue(sandbox.isRunning());
    }

    @Test
    void keepsProjectedPathsBoundToTheAllocatedWorkspaceUntilDelete() throws Exception {
        sandbox.start();
        String id = state.getContainerId();
        cli.listing = listing(id, "running");
        cli.commands.clear();
        state.setProjectedWorkspacePaths(List.of(".skills-cache/review.txt"));
        state.getWorkspaceSpec().setRoot("/next");

        assertThrows(SandboxException.SandboxConfigurationException.class, sandbox::start);
        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> client.serializeState(state));
        assertEquals(List.of(".skills-cache/review.txt"), state.getProjectedWorkspacePaths());
        assertEquals(id, state.getContainerId());
        assertTrue(cli.commands.isEmpty());

        client.delete(sandbox);
        assertNull(state.getContainerId());
        assertNull(state.getProjectedWorkspacePaths());
        client.resume(state).start();
        assertTrue(
                cli.commands.contains(
                        List.of("exec", state.getContainerId(), "mkdir", "-p", "/next")));
    }

    @Test
    void repeatedStartProbesFromRootAndNeverRestoresOnUnknownExitOne() throws Exception {
        sandbox.start();
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        state.setSnapshot(snapshot);
        cli.commands.clear();
        cli.listing = listing(state.getContainerId(), "running");
        cli.failOn = "exec";
        cli.exitCode = 1;
        cli.stderr = "";
        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        assertEquals(List.of("list", "exec"), cli.operations());
        assertEquals(List.of("exec", "--workdir", "/"), cli.commands.get(1).subList(0, 3));
        verifyNoInteractions(snapshot);
        assertTrue(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    @Test
    void mapsArchiveFailuresToWorkspaceErrors() throws Exception {
        sandbox.start();
        cli.failOn = "exec";
        SandboxException write = assertThrows(SandboxException.class, sandbox::persistWorkspace);
        assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR, write.getErrorCode());
        SandboxException read =
                assertThrows(
                        SandboxException.class,
                        () -> sandbox.hydrateWorkspace(InputStream.nullInputStream()));
        assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR, read.getErrorCode());
    }

    @Test
    void batchTransfersKeepAnErrorMessageForFailuresWithoutDetails() throws Exception {
        sandbox.start();
        cli.ioFailure = new IOException();
        IOException download = assertThrows(IOException.class, () -> sandbox.downloadFile("a"));
        IOException upload =
                assertThrows(IOException.class, () -> sandbox.uploadFile("a", new byte[0]));
        assertFalse(download.getMessage().isBlank());
        assertFalse(upload.getMessage().isBlank());
        assertEquals(cli.ioFailure, download.getCause());
        assertEquals(cli.ioFailure, upload.getCause());
    }

    @Test
    void createsNamedContainerAndPassesLargeScriptOnStdin() throws Exception {
        state.getWorkspaceSpec().getEnvironment().put("GREETING", "hello world");
        sandbox.start();
        String id = state.getContainerId();
        assertEquals(
                List.of(
                        "create",
                        "--name",
                        id,
                        "--label",
                        "io.agentscope.session=" + state.getSessionId()),
                cli.commands.get(0).subList(0, 5));
        assertTrue(cli.commands.get(0).contains("alpine:3.23"));
        assertEquals(List.of("start", id), cli.commands.get(1));
        assertEquals(List.of("exec", id, "mkdir", "-p", "/my project"), cli.commands.get(2));

        String script = "echo '你好'\n#" + "a".repeat(200_000);
        sandbox.exec(null, script, 17);
        List<String> args = cli.commands.get(3);
        assertEquals(
                List.of(
                        "exec",
                        "-i",
                        "--workdir",
                        "/my project",
                        "--env",
                        "GREETING=hello world",
                        id,
                        "sh",
                        "-c"),
                args.subList(0, 9));
        assertFalse(args.contains(script));
        assertArrayEquals(script.getBytes(StandardCharsets.UTF_8), cli.input);
        assertEquals(Integer.toString(cli.input.length), args.get(args.size() - 1));
        assertEquals(17, cli.timeout);
    }

    @Test
    void restartsStoppedContainerAndNeverDeletesItOnFailedProbe() throws Exception {
        sandbox.start();
        sandbox.stop();
        String id = state.getContainerId();
        cli.listing = listing(id, "stopped");
        cli.commands.clear();
        assertFalse(sandbox.supportsFileTransfer("file"));
        assertThrows(
                SandboxException.SandboxRuntimeException.class,
                () -> sandbox.exec(null, "pwd", 10));
        cli.failOn = "exec";
        cli.exitCode = 1;
        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();
        assertEquals(List.of("list", "start", "exec"), cli.operations());
        assertEquals(List.of("start", id), cli.commands.get(1));
        assertTrue(state.isWorkspaceRootReady());
        assertEquals(id, state.getContainerId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "stopped", "missing"})
    void appliesCurrentSettingsOnlyWhenReplacingAMissingContainer(String status) throws Exception {
        sandbox.start();
        sandbox.stop();
        String id = state.getContainerId();
        cli.commands.clear();
        if (!status.equals("missing")) {
            cli.listing = listing(id, status);
        }
        AppleContainerSandboxState restored =
                (AppleContainerSandboxState) client.deserializeState(client.serializeState(state));
        restored.setWorkspaceSpec(new WorkspaceSpec());
        var options =
                new AppleContainerSandboxClientOptions().image("next:2").workspaceRoot("/next");
        var resumed = client.resume(restored, options);
        resumed.start();
        if (status.equals("missing")) {
            assertNotEquals(id, restored.getContainerId());
            assertEquals("next:2", restored.getImage());
            assertEquals("/next", restored.getWorkspaceSpec().getRoot());
            assertEquals(List.of("list", "create", "start", "exec"), cli.operations());
            assertTrue(cli.commands.get(1).contains("next:2"));
            assertTrue(cli.commands.get(3).contains("/next"));
        } else {
            assertEquals(id, restored.getContainerId());
            assertEquals("alpine:3.23", restored.getImage());
            assertEquals("/my project", restored.getWorkspaceSpec().getRoot());
            assertFalse(cli.operations().contains("create"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"list", "delete"})
    void lookupAndRemovalFailuresKeepTheOriginalIdentity(String failure) throws Exception {
        sandbox.start();
        String id = state.getContainerId();
        cli.commands.clear();
        cli.listing = listing(id, "running");
        cli.failOn = failure;
        if ("list".equals(failure)) {
            assertThrows(SandboxException.SandboxRuntimeException.class, sandbox::start);
            sandbox.cleanupAfterStartFailure();
            assertEquals(List.of("list"), cli.operations());
        }
        SandboxException direct = assertThrows(SandboxException.class, sandbox::shutdown);
        assertEquals(SandboxErrorCode.WORKSPACE_STOP_ERROR, direct.getErrorCode());
        assertInstanceOf(SandboxException.ExecException.class, direct.getCause());
        assertEquals(id, state.getContainerId());
        SandboxException error = assertThrows(SandboxException.class, () -> client.delete(sandbox));
        assertEquals(SandboxErrorCode.WORKSPACE_STOP_ERROR, error.getErrorCode());
        assertInstanceOf(SandboxException.ExecException.class, error.getCause());
        assertEquals(id, state.getContainerId());
        cli.failOn = null;
        client.delete(sandbox);
        assertNull(state.getContainerId());
        assertFalse(state.isWorkspaceRootReady());
    }

    @Test
    void timedOutCreateReconcilesOnlyTheLabeledAllocation() throws Exception {
        cli.timeoutOnCreate = true;
        assertThrows(SandboxException.SandboxRuntimeException.class, sandbox::start);
        String id = cli.commands.get(0).get(2);
        cli.listing = listing(id, "stopped");
        sandbox.cleanupAfterStartFailure();
        assertEquals(List.of("create", "list", "delete"), cli.operations());
        assertTrue(cli.commands.get(1).contains("io.agentscope.session=" + state.getSessionId()));
        assertEquals(List.of("delete", "--force", id), cli.commands.get(2));
        assertNull(state.getContainerId());
    }

    @Test
    void cleansUpOnlyConfirmedNewAllocations() throws Exception {
        cli.failOn = "create";
        assertThrows(SandboxException.SandboxRuntimeException.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();
        assertEquals(List.of("create"), cli.operations());
        cli.commands.clear();
        cli.failOn = "start";
        assertThrows(SandboxException.SandboxRuntimeException.class, sandbox::start);
        String id = state.getContainerId();
        cli.listing = listing(id, "stopped");
        sandbox.cleanupAfterStartFailure();
        assertEquals(List.of("create", "start", "list", "delete"), cli.operations());
        assertEquals(List.of("delete", "--force", id), cli.commands.get(3));
        assertNull(state.getContainerId());
    }

    @Test
    void copiesBytesWithLiteralPathsAndCleansUpStagingFileEvenOnFailure() throws Exception {
        sandbox.start();
        String file = "dir/a '$(foo).bin";
        String target = "/my project/" + file;
        assertTrue(sandbox.supportsFileTransfer(file));
        assertTrue(sandbox.supportsFileTransfer(target));
        cli.commands.clear();
        byte[] bytes = {0, (byte) 255, 10};
        sandbox.uploadFile(file, bytes);
        List<String> mkdir = cli.commands.get(0);
        assertTrue(mkdir.get(4).contains("mkdir -p"));
        assertEquals(List.of("/my project/dir", target), mkdir.subList(6, 8));
        assertEquals(state.getContainerId() + ":" + target, cli.commands.get(1).get(2));
        assertFalse(Files.exists(cli.staging));
        cli.commands.clear();
        assertArrayEquals(bytes, sandbox.downloadFile(target));
        assertEquals(List.of("exec"), cli.operations());
        List<String> download = cli.commands.get(0);
        assertEquals(List.of("exec", state.getContainerId(), "sh", "-c"), download.subList(0, 4));
        assertTrue(download.get(4).contains("test -f \"$1\""));
        assertTrue(download.get(4).contains("exec cat \"$1\""));
        assertEquals(target, download.get(6));

        cli.failOn = "cp";
        assertThrows(SandboxException.ExecException.class, () -> sandbox.uploadFile(file, bytes));
        assertFalse(Files.exists(cli.staging));
        cli.failOn = "exec";
        SandboxException.ExecException error =
                assertThrows(
                        SandboxException.ExecException.class, () -> sandbox.downloadFile(file));
        assertEquals(7, error.getExitCode());
        assertEquals("failed exec", error.getStderr());
    }

    @Test
    void transfersColonPathsAsLiteralArgumentsWithoutContainerCp() throws Exception {
        sandbox.start();
        cli.commands.clear();
        String file = "data/set:1/a '$(foo).bin";
        byte[] bytes = {0, (byte) 255, 10};
        assertTrue(sandbox.supportsFileTransfer(file));
        sandbox.uploadFile(file, bytes);
        assertEquals(List.of("exec"), cli.operations());
        assertTrue(cli.commands.get(0).contains("/my project/" + file));
        assertArrayEquals(bytes, cli.input);
        assertArrayEquals(bytes, sandbox.downloadFile(file));
    }

    @Test
    void transfersEmptyFiles() throws Exception {
        sandbox.start();
        sandbox.uploadFile("empty.bin", new byte[0]);
        assertArrayEquals(new byte[0], sandbox.downloadFile("empty.bin"));
        assertFalse(Files.exists(cli.staging));
    }

    @Test
    void interruptedUploadPreservesInterruptAndDoesNotInvokeCli() throws Exception {
        sandbox.start();
        cli.commands.clear();
        try {
            Thread.currentThread().interrupt();
            assertThrows(
                    InterruptedIOException.class,
                    () -> sandbox.uploadFile("file.bin", new byte[] {1}));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(cli.commands.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void rejectsUnsafePathsBeforeInvokingCli() throws Exception {
        sandbox.start();
        cli.commands.clear();
        for (String path :
                List.of(
                        "",
                        "/my project",
                        "/my project2/foo",
                        "a/../b",
                        "a//b",
                        "a/",
                        "../x",
                        "a\\b",
                        "/tmp/a")) {
            assertFalse(sandbox.supportsFileTransfer(path), path);
            assertThrows(
                    IllegalArgumentException.class, () -> sandbox.uploadFile(path, new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> sandbox.downloadFile(path));
        }
        assertTrue(cli.commands.isEmpty());
    }

    private static String listing(String id, String status) {
        return "[{\"id\":\"" + id + "\",\"status\":{\"state\":\"" + status + "\"}}]";
    }

    private static class RecordingCli extends AppleContainerCli {
        final List<List<String>> commands = new ArrayList<>();
        String listing = "[]";
        String failOn;
        String stderr = "failed exec";
        IOException ioFailure;
        int exitCode = 7;
        boolean timeoutOnCreate;
        Path staging;
        byte[] input;
        int timeout;

        @Override
        void checkHost() {}

        @Override
        void checkCli() {}

        @Override
        ExecResult run(List<String> args, int seconds, InputStream stdin, OutputStream stdout)
                throws IOException {
            commands.add(args);
            if (ioFailure != null) {
                throw ioFailure;
            }
            timeout = seconds;
            String operation = args.get(0);
            if (timeoutOnCreate && operation.equals("create")) {
                throw new SandboxException.ExecTimeoutException("create", seconds);
            }
            if (operation.equals("cp")) {
                staging = Path.of(args.get(1));
                input = Files.readAllBytes(staging);
            }
            if (operation.equals(failOn)) {
                throw new SandboxException.ExecException(exitCode, "", stderr);
            }
            if (stdin != null) {
                input = stdin.readAllBytes();
            }
            if (stdout != null) {
                stdout.write(input);
            }
            return new ExecResult(0, operation.equals("list") ? listing : "", "", false);
        }

        List<String> operations() {
            return commands.stream().map(args -> args.get(0)).toList();
        }
    }
}
