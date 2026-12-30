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
package io.agentscope.extensions.sandbox.kubernetes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.agentscope.core.message.ToolExecutionDetails;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.extensions.sandbox.kubernetes.client.CommandExecutor;
import io.agentscope.extensions.sandbox.kubernetes.client.Filesystem;
import io.agentscope.extensions.sandbox.kubernetes.client.Sandbox;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxRequestException;
import io.agentscope.extensions.sandbox.kubernetes.client.model.ExecutionResult;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class KubernetesSandboxTest {

    private CommandExecutor commands;
    private Filesystem files;
    private Sandbox sdkSandbox;
    private KubernetesSandboxState state;
    private KubernetesSandbox sandbox;

    @BeforeEach
    void setUp() {
        commands = mock(CommandExecutor.class);
        files = mock(Filesystem.class);
        sdkSandbox = mock(Sandbox.class);
        when(sdkSandbox.commands()).thenReturn(commands);
        when(sdkSandbox.files()).thenReturn(files);
        when(sdkSandbox.isActive()).thenReturn(true);

        state = new KubernetesSandboxState();
        state.setSessionId("session-1");
        state.setWorkspaceSpec(new io.agentscope.harness.agent.sandbox.WorkspaceSpec());
        state.setWorkspaceRoot("/workspace");
        state.setFileApiBaseDir("/workspace");
        sandbox = new KubernetesSandbox(state, sdkSandbox);
    }

    @Test
    void doExecWrapsCommandWithWorkspaceCd() throws Exception {
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(new ExecutionResult("out", "", 0));

        ExecResult result = sandbox.doExec(null, "echo hi", 30);

        assertEquals(0, result.exitCode());
        assertEquals("out", result.stdout());
        ArgumentCaptor<String> cmd = ArgumentCaptor.forClass(String.class);
        verify(commands).run(cmd.capture(), eq(Duration.ofSeconds(30)));
        assertEquals("cd '/workspace' && (\necho hi\n)", cmd.getValue());
    }

    @Test
    void httpWaitFailureReachesToolAsUnknownRatherThanProcessTimeout() {
        when(commands.run(anyString(), any(Duration.class)))
                .thenThrow(
                        new SandboxRequestException(
                                "Execution outcome unknown; inspect state before retrying",
                                null,
                                new java.net.http.HttpTimeoutException("wait expired"),
                                true));
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(sandbox);
        ToolResultBlock result =
                new ShellExecuteTool(filesystem).execute(null, "side-effect", null, 300);
        assertEquals(ToolExecutionDetails.Outcome.UNKNOWN, result.getExecutionDetails().outcome());
        assertEquals(null, result.getExecutionDetails().exitCode());
        verify(commands).run(anyString(), eq(Duration.ofSeconds(300)));
    }

    @Test
    void confirmedRuntimeTimeoutPreservesPartialOutputAndExitCode() {
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(
                        new ExecutionResult(
                                "before", "Command timed out after 2 seconds", 124, true));
        SandboxException.ExecException error =
                assertThrows(
                        SandboxException.ExecException.class,
                        () -> sandbox.doExec(null, "echo before; sleep 10", 2));
        assertEquals(124, error.getExitCode());
        assertEquals("before", error.getStdout());
        assertTrue(error.isTimedOut());
    }

    @Test
    void exitCode124AloneDoesNotConfirmRuntimeTimeout() {
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(new ExecutionResult("before", "process exited", 124));

        SandboxException.ExecException error =
                assertThrows(
                        SandboxException.ExecException.class,
                        () -> sandbox.doExec(null, "exit 124", 2));

        assertFalse(error.isTimedOut());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"cat <<'EOF'\nhello\nEOF", "echo hi\n# comment", "echo hi \\", "echo hi"})
    void doExecKeepsClosingParenOnItsOwnLine(String command) throws Exception {
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(new ExecutionResult("done", "", 0));

        ExecResult result = sandbox.doExec(null, command, 30);

        assertEquals(0, result.exitCode());
        ArgumentCaptor<String> cmd = ArgumentCaptor.forClass(String.class);
        verify(commands).run(cmd.capture(), eq(Duration.ofSeconds(30)));
        String wrapped = cmd.getValue();
        assertEquals("cd '/workspace' && (\n" + command + "\n)", wrapped);
        // Closing ')' must be on its own line, not glued to the last payload line.
        assertTrue(wrapped.endsWith("\n)"));
        String lastPayloadLine = command.substring(command.lastIndexOf('\n') + 1);
        assertFalse(wrapped.contains(lastPayloadLine + ")"));
    }

    @Test
    void doExecRejectsNullOrBlankCommand() {
        SandboxException.ExecException nullEx =
                assertThrows(
                        SandboxException.ExecException.class, () -> sandbox.doExec(null, null, 30));
        assertEquals("empty command rejected by KubernetesSandbox", nullEx.getStderr());

        SandboxException.ExecException blankEx =
                assertThrows(
                        SandboxException.ExecException.class,
                        () -> sandbox.doExec(null, "  \t", 30));
        assertEquals("empty command rejected by KubernetesSandbox", blankEx.getStderr());
    }

    @Test
    void hydrateUsesFileApiWhenConfigured() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        byte[] tar = "fake-tar".getBytes();

        sandbox.doHydrateWorkspace(new ByteArrayInputStream(tar));

        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> content = ArgumentCaptor.forClass(byte[].class);
        verify(files).write(path.capture(), content.capture());
        assertTrue(path.getValue().startsWith(".agentscope-tmp/ws-hydrate-"));
        assertArrayEquals(tar, content.getValue());
        ArgumentCaptor<String> cmd = ArgumentCaptor.forClass(String.class);
        verify(commands, atLeastOnce()).run(cmd.capture());
        String tarCmd = "tar -xpf '/workspace/" + path.getValue() + "' -C '/workspace'";
        String extractCmd =
                cmd.getAllValues().stream()
                        .filter(c -> c.contains("tar -xpf "))
                        .findFirst()
                        .orElseThrow();
        assertTrue(extractCmd.contains("flock 9 && " + tarCmd));
        assertTrue(extractCmd.contains("9>>'/tmp/.agentscope-hydrate-"));
        assertTrue(extractCmd.contains("else " + tarCmd + "; fi"));
    }

    @Test
    void hydrateSerializesExtractionPerWorkspaceRootWithDistinctTempArchives() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));

        sandbox.doHydrateWorkspace(new ByteArrayInputStream("tar-one".getBytes()));
        state.setWorkspaceRoot("/workspace/");
        state.setFileApiBaseDir("/workspace/");
        sandbox.doHydrateWorkspace(new ByteArrayInputStream("tar-two".getBytes()));
        state.setWorkspaceRoot("/workspace-alt");
        state.setFileApiBaseDir("/workspace-alt");
        sandbox.doHydrateWorkspace(new ByteArrayInputStream("tar-three".getBytes()));

        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        verify(files, times(3)).write(path.capture(), any(byte[].class));
        assertNotEquals(path.getAllValues().get(0), path.getAllValues().get(1));

        ArgumentCaptor<String> cmd = ArgumentCaptor.forClass(String.class);
        verify(commands, atLeastOnce()).run(cmd.capture());
        List<String> extracts =
                cmd.getAllValues().stream().filter(c -> c.contains("tar -xpf ")).toList();
        assertEquals(3, extracts.size());
        String lock1 = parseLockPath(extracts.get(0));
        String lock2 = parseLockPath(extracts.get(1));
        String lock3 = parseLockPath(extracts.get(2));
        assertTrue(lock1.startsWith("/tmp/.agentscope-hydrate-"));
        assertEquals(lock1, lock2);
        assertNotEquals(lock1, lock3);
    }

    @Test
    void hydrateExtractFailureCleansUpTempArchive() throws Exception {
        when(commands.run(contains("tar -xpf ")))
                .thenReturn(new ExecutionResult("", "File exists", 2));
        when(commands.run(argThat(c -> !c.contains("tar -xpf "))))
                .thenReturn(new ExecutionResult("", "", 0));

        SandboxException.SandboxRuntimeException error =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> sandbox.doHydrateWorkspace(new ByteArrayInputStream(new byte[] {1})));
        assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR, error.getErrorCode());
        assertTrue(error.getMessage().contains("exit=2"));
        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        verify(files).write(path.capture(), any(byte[].class));
        verify(commands).run(eq("rm -f '/workspace/" + path.getValue() + "'"));
    }

    @Test
    void hydrateConcurrentExtractionWithRealFlockAndTarSucceeds(@TempDir Path tempDir)
            throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        KubernetesSandboxState localState = new KubernetesSandboxState();
        localState.setSessionId("concurrent-session");
        WorkspaceSpec localSpec = new WorkspaceSpec();
        localSpec.setRoot(workspace.toString());
        localState.setWorkspaceSpec(localSpec);
        localState.setWorkspaceRoot(workspace.toString());
        localState.setFileApiBaseDir(workspace.toString());

        Queue<String> recordedCommands = new ConcurrentLinkedQueue<>();
        Filesystem localFiles = mock(Filesystem.class, withSettings().stubOnly());
        doAnswer(
                        inv -> {
                            Path target = workspace.resolve((String) inv.getArgument(0));
                            Files.createDirectories(target.getParent());
                            Files.write(target, (byte[]) inv.getArgument(1));
                            return null;
                        })
                .when(localFiles)
                .write(anyString(), any(byte[].class));
        CommandExecutor localCommands = mock(CommandExecutor.class, withSettings().stubOnly());
        when(localCommands.run(anyString()))
                .thenAnswer(
                        inv -> {
                            String command = inv.getArgument(0);
                            recordedCommands.add(command);
                            return runShellCommand(command);
                        });
        Sandbox localSdk = mock(Sandbox.class, withSettings().stubOnly());
        when(localSdk.isActive()).thenReturn(true);
        when(localSdk.files()).thenReturn(localFiles);
        when(localSdk.commands()).thenReturn(localCommands);
        // Construct before the platform assumption so missing WorkspaceSpec fails everywhere.
        KubernetesSandbox localSandbox = new KubernetesSandbox(localState, localSdk);

        Assumptions.assumeTrue(
                !OS.WINDOWS.isCurrentOs()
                        && commandAvailable("sh")
                        && commandAvailable("tar")
                        && commandAvailable("flock"),
                "Requires POSIX OS with sh, tar, and flock");

        Path sourceRoot = tempDir.resolve("src");
        Path source = Files.createDirectories(sourceRoot.resolve("skills/demo"));
        Files.writeString(source.resolve("guide.md"), "concurrent hydrate content");
        Files.writeString(sourceRoot.resolve("AGENTS.md"), "agent rules");
        for (int i = 0; i < 16; i++) {
            Files.writeString(source.resolve("file-" + i + ".txt"), "payload-" + i);
        }
        Path archive = tempDir.resolve("workspace.tar");
        ExecutionResult pack =
                runProcess(
                        Duration.ofSeconds(20),
                        "tar",
                        "-cf",
                        archive.toString(),
                        "-C",
                        sourceRoot.toString(),
                        ".");
        assertEquals(0, pack.getExitCode(), pack.getStderr());
        byte[] tarBytes = Files.readAllBytes(archive);

        CyclicBarrier barrier = new CyclicBarrier(4);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(
                        pool.submit(
                                () -> {
                                    barrier.await(15, TimeUnit.SECONDS);
                                    localSandbox.doHydrateWorkspace(
                                            new ByteArrayInputStream(tarBytes));
                                    return null;
                                }));
            }
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
            for (String command : recordedCommands) {
                if (command.contains("9>>'")) {
                    try {
                        Files.deleteIfExists(Path.of(parseLockPath(command)));
                    } catch (IOException ignored) {
                        // Best-effort cleanup for container-local lock file under /tmp.
                    }
                }
            }
        }
        assertEquals(
                "concurrent hydrate content",
                Files.readString(workspace.resolve("skills/demo/guide.md")));
        assertEquals("agent rules", Files.readString(workspace.resolve("AGENTS.md")));
        for (int i = 0; i < 16; i++) {
            assertEquals(
                    "payload-" + i,
                    Files.readString(workspace.resolve("skills/demo/file-" + i + ".txt")));
        }
        List<String> extracts =
                recordedCommands.stream().filter(c -> c.contains("tar -xpf ")).toList();
        assertEquals(4, extracts.size());
        for (String extract : extracts) {
            assertTrue(extract.contains("flock 9 && "), "expected flock wrapper: " + extract);
        }
        Path tmpDir = workspace.resolve(".agentscope-tmp");
        if (Files.isDirectory(tmpDir)) {
            try (Stream<Path> entries = Files.list(tmpDir)) {
                assertEquals(
                        List.of(),
                        entries.filter(p -> p.getFileName().toString().endsWith(".tar")).toList());
            }
        }
    }

    private static ExecutionResult runShellCommand(String command) throws Exception {
        return runProcess(Duration.ofSeconds(20), "sh", "-c", command);
    }

    private static ExecutionResult runProcess(Duration timeout, String... command)
            throws Exception {
        Process proc = new ProcessBuilder(command).start();
        try {
            proc.getOutputStream().close();
            CompletableFuture<String> stdoutFuture =
                    readStreamAsync(proc.getInputStream(), "stdout");
            CompletableFuture<String> stderrFuture =
                    readStreamAsync(proc.getErrorStream(), "stderr");
            if (!proc.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                throw new IllegalStateException("Command timed out: " + String.join(" ", command));
            }
            return new ExecutionResult(
                    stdoutFuture.get(5, TimeUnit.SECONDS),
                    stderrFuture.get(5, TimeUnit.SECONDS),
                    proc.exitValue());
        } catch (Exception e) {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        } catch (Error err) {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
            throw err;
        }
    }

    private static CompletableFuture<String> readStreamAsync(InputStream stream, String name) {
        CompletableFuture<String> future = new CompletableFuture<>();
        Thread reader =
                new Thread(
                        () -> {
                            try (InputStream in = stream) {
                                future.complete(
                                        new String(in.readAllBytes(), StandardCharsets.UTF_8));
                            } catch (IOException e) {
                                future.completeExceptionally(e);
                            }
                        },
                        "k8s-sandbox-test-" + name);
        reader.setDaemon(true);
        reader.start();
        return future;
    }

    private static boolean commandAvailable(String command) {
        try {
            return runProcess(
                                    Duration.ofSeconds(5),
                                    "sh",
                                    "-c",
                                    "command -v " + command + " >/dev/null 2>&1")
                            .getExitCode()
                    == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String parseLockPath(String command) {
        int start = command.indexOf("9>>'") + 4;
        int end = command.indexOf("'", start);
        return command.substring(start, end);
    }

    @Test
    void hydrateUsesExecWhenFileApiDisabled() throws Exception {
        state.setFileApiBaseDir(null);
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        byte[] tar = "fake-tar".getBytes();

        sandbox.doHydrateWorkspace(new ByteArrayInputStream(tar));

        verify(files, never()).write(anyString(), any(byte[].class));
        String b64 = Base64.getEncoder().encodeToString(tar);
        verify(commands).run(contains("echo '" + b64 + "' | base64 -d > /tmp/ws-hydrate-"));
        verify(commands)
                .run(
                        argThat(
                                c ->
                                        c.contains("flock 9 && tar -xpf '/tmp/ws-hydrate-")
                                                && c.contains("' -C '/workspace'")));
    }

    @Test
    void hydrateUsesUniqueTempArchivePerCall() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));

        sandbox.doHydrateWorkspace(new ByteArrayInputStream("tar-one".getBytes()));
        sandbox.doHydrateWorkspace(new ByteArrayInputStream("tar-two".getBytes()));

        // Concurrent transfers must never share a temp archive: a deterministic name lets
        // one call's rm -f cleanup delete another call's archive before tar -xpf runs.
        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        verify(files, org.mockito.Mockito.times(2)).write(path.capture(), any(byte[].class));
        String first = path.getAllValues().get(0);
        String second = path.getAllValues().get(1);
        assertTrue(first.startsWith(".agentscope-tmp/ws-hydrate-"));
        assertTrue(second.startsWith(".agentscope-tmp/ws-hydrate-"));
        assertTrue(!first.equals(second));
    }

    @Test
    void persistUsesUniqueTempArchivePerCall() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        when(files.read(startsWith(".agentscope-tmp/ws-persist-")))
                .thenReturn("fake-tar".getBytes());

        sandbox.doPersistWorkspace();
        sandbox.doPersistWorkspace();

        // Same uniqueness contract as hydrate: concurrent persists must not share a
        // temp archive, even if a future refactor splits the naming method.
        ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
        verify(files, org.mockito.Mockito.times(2)).read(path.capture());
        String first = path.getAllValues().get(0);
        String second = path.getAllValues().get(1);
        assertTrue(first.startsWith(".agentscope-tmp/ws-persist-"));
        assertTrue(!first.equals(second));
    }

    @Test
    void persistUsesFileApiWhenConfigured() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        byte[] tar = "fake-tar".getBytes();
        when(files.read(startsWith(".agentscope-tmp/ws-persist-"))).thenReturn(tar);

        InputStream archive = sandbox.doPersistWorkspace();

        assertArrayEquals(tar, archive.readAllBytes());
        ArgumentCaptor<String> cmd = ArgumentCaptor.forClass(String.class);
        verify(commands, org.mockito.Mockito.atLeastOnce()).run(cmd.capture());
        String tarCmd =
                cmd.getAllValues().stream()
                        .filter(c -> c.contains("tar "))
                        .findFirst()
                        .orElseThrow();
        assertTrue(tarCmd.contains("-cf '/workspace/.agentscope-tmp/ws-persist-"));
        // The temp archive lives inside the workspace; it must exclude itself.
        assertTrue(tarCmd.contains("--exclude=./.agentscope-tmp"));
    }

    @Test
    void supportsFileTransferOnlyUnderFileApiBaseDir() {
        assertTrue(sandbox.supportsFileTransfer("/workspace/src/Foo.java"));
        assertTrue(!sandbox.supportsFileTransfer("/etc/passwd"));
        assertTrue(!sandbox.supportsFileTransfer("/workspace"));
        assertTrue(!sandbox.supportsFileTransfer("/workspace/../etc/passwd"));

        state.setFileApiBaseDir(null);
        assertTrue(!sandbox.supportsFileTransfer("/workspace/src/Foo.java"));
    }

    @Test
    void uploadFileCreatesParentAndWritesRelativePath() throws Exception {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        byte[] content = "hello".getBytes();

        sandbox.uploadFile("/workspace/src/Foo.java", content);

        verify(commands).run(eq("mkdir -p '/workspace/src'"));
        verify(files).write(eq("src/Foo.java"), eq(content));
    }

    @Test
    void downloadFileReadsRelativePath() throws Exception {
        byte[] content = "bytes".getBytes();
        when(files.read(eq("out/report.pdf"))).thenReturn(content);

        assertArrayEquals(content, sandbox.downloadFile("/workspace/out/report.pdf"));
    }

    @Test
    void fileTransferFailsClearlyWhenConnectionIsClosed() {
        when(sdkSandbox.isActive()).thenReturn(false);

        SandboxException uploadFailure =
                assertThrows(
                        SandboxException.class,
                        () -> sandbox.uploadFile("/workspace/src/Foo.java", new byte[] {1}));
        SandboxException downloadFailure =
                assertThrows(
                        SandboxException.class,
                        () -> sandbox.downloadFile("/workspace/src/Foo.java"));

        assertEquals("Kubernetes sandbox connection has been closed", uploadFailure.getMessage());
        assertEquals("Kubernetes sandbox connection has been closed", downloadFailure.getMessage());
        assertEquals(SandboxErrorCode.SANDBOX_CONNECTION_CLOSED, uploadFailure.getErrorCode());
        assertEquals(SandboxErrorCode.SANDBOX_CONNECTION_CLOSED, downloadFailure.getErrorCode());
        verify(commands, never()).run(anyString());
        verify(files, never()).read(anyString());
        verify(files, never()).write(anyString(), org.mockito.ArgumentMatchers.<byte[]>any());
    }

    @Test
    void operationalEntryPointsFailClearlyWhenConnectionIsClosed() {
        when(sdkSandbox.isActive()).thenReturn(false);

        SandboxException execFailure =
                assertThrows(SandboxException.class, () -> sandbox.doExec(null, "echo hi", 30));
        SandboxException persistFailure =
                assertThrows(SandboxException.class, sandbox::doPersistWorkspace);
        SandboxException hydrateFailure =
                assertThrows(
                        SandboxException.class,
                        () -> sandbox.doHydrateWorkspace(new ByteArrayInputStream(new byte[] {1})));

        assertEquals(SandboxErrorCode.SANDBOX_CONNECTION_CLOSED, execFailure.getErrorCode());
        assertEquals(SandboxErrorCode.SANDBOX_CONNECTION_CLOSED, persistFailure.getErrorCode());
        assertEquals(SandboxErrorCode.SANDBOX_CONNECTION_CLOSED, hydrateFailure.getErrorCode());
        verify(commands, never()).run(anyString());
        verify(commands, never()).run(anyString(), any(Duration.class));
        verify(files, never()).read(anyString());
        verify(files, never()).write(anyString(), org.mockito.ArgumentMatchers.<byte[]>any());
    }

    @Test
    void persistUsesExecWhenFileApiDisabled() throws Exception {
        state.setFileApiBaseDir("");
        byte[] tar = "fake-tar".getBytes();
        // GNU base64 wraps output; the decoder must tolerate embedded newlines.
        String wrapped = Base64.getMimeEncoder(4, "\n".getBytes()).encodeToString(tar);
        when(commands.run(anyString())).thenReturn(new ExecutionResult(wrapped, "", 0));

        InputStream archive = sandbox.doPersistWorkspace();

        assertArrayEquals(tar, archive.readAllBytes());
        verify(commands).run(contains("| base64"));
    }

    @Test
    void setupRejectsConfirmedMkdirTimeout() {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "timed out", 124));
        SandboxException.SandboxRuntimeException error =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class, sandbox::doSetupWorkspace);
        assertTrue(error.getMessage().contains("exit=124"));
    }

    @Test
    void hydrateDoesNotTransferArchiveAfterMkdirTimeout() {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "timed out", 124));
        assertThrows(
                SandboxException.SandboxRuntimeException.class,
                () -> sandbox.doHydrateWorkspace(new ByteArrayInputStream(new byte[0])));
        verify(files, never()).write(anyString(), any(byte[].class));
        verify(commands).run("mkdir -p '/workspace'");
    }

    @Test
    void uploadDoesNotWriteAfterMkdirTimeout() {
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "timed out", 124));
        assertThrows(
                SandboxException.SandboxRuntimeException.class,
                () -> sandbox.uploadFile("/workspace/nested/file", new byte[0]));
        verify(files, never()).write(anyString(), any(byte[].class));
    }
}
