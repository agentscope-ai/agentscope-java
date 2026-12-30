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
package io.agentscope.harness.agent.sandbox.impl.bubblewrap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.impl.bubblewrap.BubblewrapSandbox.HostEnvironment;
import io.agentscope.harness.agent.sandbox.impl.bubblewrap.BubblewrapSandbox.ProcessResult;
import io.agentscope.harness.agent.sandbox.impl.bubblewrap.BubblewrapSandbox.RawProcessResult;
import io.agentscope.harness.agent.sandbox.layout.BindMountEntry;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BubblewrapSandboxTest {

    @Test
    void buildsIsolatedBwrapArgvWithReadOnlySystemMountsAndNetworkToggle(@TempDir Path tempDir)
            throws Exception {
        Path cacheDir = tempDir.resolve("pkg-cache");
        Path roRepo = tempDir.resolve("repo-ro");
        Files.createDirectories(roRepo);

        WorkspaceSpec wsSpec = new WorkspaceSpec();
        wsSpec.getEnvironment().put("SPEC_VAR", "from-spec");
        wsSpec.getEnvironment().put("SHARED_VAR", "spec-val");
        BindMountEntry roMount = new BindMountEntry();
        roMount.setHostPath(roRepo.toString());
        roMount.setReadOnly(true);
        wsSpec.getEntries().put("mounted/repo", roMount);

        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        BubblewrapSandboxClientOptions options =
                new BubblewrapSandboxClientOptions()
                        .hostBaseDir(tempDir.resolve("sandboxes").toString())
                        .hostCacheDir(cacheDir.toString())
                        .environment(Map.of("OPT_VAR", "from-opt", "SHARED_VAR", "opt-val"))
                        .additionalArgs("--unshare-cgroup-try");

        BubblewrapSandboxState state =
                (BubblewrapSandboxState) client.create(wsSpec, null, options).getState();

        FakeLinuxHost host = new FakeLinuxHost();
        host.dirs.addAll(List.of("/usr", "/etc/resolv.conf", "/etc/hosts", "/etc/ssl", "/lib64"));
        host.symlinks.put("/bin", "usr/bin");
        host.symlinks.put("/lib", "usr/lib");

        FakeBubblewrapSandbox sandbox = new FakeBubblewrapSandbox(state, host);
        sandbox.start();

        assertFalse(state.isAllowNetwork(), "allowNetwork must default to false");
        List<String> argv = sandbox.buildBwrapCommand(List.of("sh", "-c", "echo hi"), "/workspace");

        assertEquals("bwrap", argv.get(0));
        assertContainsSequence(argv, "--die-with-parent", "--new-session", "--unshare-all");
        assertContainsSequence(argv, "--proc", "/proc", "--dev", "/dev");
        assertContainsSequence(argv, "--bind", state.getHostWorkdir(), "/workspace");
        assertContainsSequence(argv, "--bind", state.getHostTmpdir(), "/tmp");
        assertContainsSequence(argv, "--bind", state.getHostCacheDir(), "/tmp/.agentscope-cache");
        assertFalse(argv.contains("--share-net"));

        assertContainsSequence(argv, "--ro-bind", "/usr", "/usr");
        assertContainsSequence(argv, "--dir", "/etc");
        assertContainsSequence(argv, "--ro-bind", "/etc/resolv.conf", "/etc/resolv.conf");
        assertContainsSequence(argv, "--ro-bind", "/etc/ssl", "/etc/ssl");
        assertContainsSequence(argv, "--symlink", "usr/bin", "/bin");
        assertContainsSequence(argv, "--symlink", "usr/lib", "/lib");
        assertContainsSequence(argv, "--ro-bind", "/lib64", "/lib64");
        assertContainsSequence(
                argv,
                "--ro-bind",
                io.agentscope.harness.agent.sandbox.WorkspaceMountSupport.normalizedHostPath(
                        roRepo.toString()),
                "/workspace/mounted/repo");

        assertTrue(argv.contains("--unshare-cgroup-try"));
        assertTrue(argv.contains("--clearenv"));
        assertContainsSequence(argv, "--setenv", "HOME", "/workspace");
        assertContainsSequence(argv, "--setenv", "SPEC_VAR", "from-spec");
        assertContainsSequence(argv, "--setenv", "OPT_VAR", "from-opt");
        assertContainsSequence(argv, "--setenv", "SHARED_VAR", "opt-val");
        assertContainsSequence(argv, "--setenv", "PWD", "/workspace");
        assertContainsSequence(argv, "--chdir", "/workspace", "--", "sh", "-c", "echo hi");

        // Enabling allowNetwork appends --share-net while preserving --unshare-all for other ns.
        state.setAllowNetwork(true);
        List<String> netArgv = sandbox.buildBwrapCommand(List.of("true"), "/workspace");
        assertTrue(netArgv.contains("--unshare-all"));
        assertTrue(netArgv.contains("--share-net"));
    }

    @Test
    void execStreamsLargeShellProgramOverStdinInsteadOfArgv(@TempDir Path tempDir)
            throws Exception {
        BubblewrapSandboxState state = newState(tempDir);
        FakeBubblewrapSandbox sandbox = new FakeBubblewrapSandbox(state, new FakeLinuxHost());
        sandbox.start();

        String largeProgram = "echo ok #" + "x".repeat(120_000);
        ExecResult res = sandbox.exec(RuntimeContext.empty(), largeProgram, 30);

        assertEquals(0, res.exitCode());
        assertNotNull(sandbox.lastExecArgv);
        assertFalse(sandbox.lastExecArgv.contains(largeProgram));
        assertArrayEquals(largeProgram.getBytes(StandardCharsets.UTF_8), sandbox.lastExecStdin);
    }

    @Test
    void failsWithActionableErrorsOnNonLinuxOrMissingBwrapBinary(@TempDir Path tempDir) {
        BubblewrapSandboxState nonLinuxState = newState(tempDir);
        HostEnvironment macHost =
                new FakeLinuxHost() {
                    @Override
                    public String osName() {
                        return "Mac OS X";
                    }
                };
        BubblewrapSandbox macSandbox = new BubblewrapSandbox(nonLinuxState, macHost);
        SandboxException.SandboxConfigurationException osErr =
                assertThrows(
                        SandboxException.SandboxConfigurationException.class, macSandbox::start);
        assertTrue(osErr.getMessage().contains("requires a Linux host"));
        assertTrue(osErr.getMessage().contains("Mac OS X"));

        BubblewrapSandboxState missingBinState = newState(tempDir);
        missingBinState.setBwrapBinary("nonexistent-bwrap-binary-xyz");
        BubblewrapSandbox missingBinSandbox =
                new BubblewrapSandbox(missingBinState, new FakeLinuxHost());
        SandboxException.SandboxConfigurationException binErr =
                assertThrows(
                        SandboxException.SandboxConfigurationException.class,
                        missingBinSandbox::start);
        assertTrue(binErr.getMessage().contains("nonexistent-bwrap-binary-xyz"));
        assertTrue(binErr.getMessage().contains("Install bubblewrap"));
    }

    @Test
    void validatesWorkspaceMountPathsAndOverlappingHostDirectories(@TempDir Path tempDir)
            throws Exception {
        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        for (String badRoot :
                List.of("relative/path", "/proc", "/dev", "/tmp", "/tmp/sub", "/usr", "/a/../b")) {
            assertThrows(
                    SandboxException.SandboxConfigurationException.class,
                    () ->
                            client.create(
                                    new WorkspaceSpec(),
                                    null,
                                    new BubblewrapSandboxClientOptions().workspaceRoot(badRoot)));
        }

        BubblewrapSandboxState state = newState(tempDir);
        Path shared = Files.createDirectories(tempDir.resolve("shared"));
        state.setHostWorkdir(shared.toString());
        state.setHostTmpdir(shared.resolve("nested-tmp").toString());
        Files.createDirectories(Path.of(state.getHostTmpdir()));

        FakeBubblewrapSandbox overlapping = new FakeBubblewrapSandbox(state, new FakeLinuxHost());
        assertThrows(SandboxException.SandboxConfigurationException.class, overlapping::start);
    }

    @Test
    void retentionResumeFailureCleanupAndSnapshotRecovery(@TempDir Path tempDir) throws Exception {
        BubblewrapFilesystemSpec spec =
                new BubblewrapFilesystemSpec()
                        .hostBaseDir(tempDir.toString())
                        .allowNetwork(true)
                        .releasePolicy(SandboxReleasePolicy.RETAIN);
        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
        assertTrue(spec.toSandboxContext().getClient().supportsRetention());

        Path snapshotsDir = tempDir.resolve("snapshots");
        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        Sandbox created =
                client.create(
                        new WorkspaceSpec(),
                        new LocalSnapshotSpec(snapshotsDir.toString()),
                        new BubblewrapSandboxClientOptions().hostBaseDir(tempDir.toString()));
        BubblewrapSandboxState state = (BubblewrapSandboxState) created.getState();

        // 1. Start, stop (persists snapshot and retains host directories).
        FakeBubblewrapSandbox first = new FakeBubblewrapSandbox(state, new FakeLinuxHost());
        first.start();
        String firstWorkdir = state.getHostWorkdir();
        assertTrue(Files.isDirectory(Path.of(firstWorkdir)));
        first.stop();
        assertTrue(state.isWorkspaceRootReady());
        assertTrue(Files.isDirectory(Path.of(firstWorkdir)));

        // 2. Serialize + deserialize state and resume cleanly reusing the same host directory.
        String json = client.serializeState(state);
        BubblewrapSandboxState restored = (BubblewrapSandboxState) client.deserializeState(json);
        FakeBubblewrapSandbox resumed = new FakeBubblewrapSandbox(restored, new FakeLinuxHost());
        resumed.start();
        assertEquals(firstWorkdir, restored.getHostWorkdir());
        assertEquals(0, resumed.hydrateCalls, "Preserved directory must take Branch A");
        resumed.stop();

        // 3. Failed resume probe preserves retained host directory and projection metadata.
        restored.setWorkspaceProjectionHash("hash-v1");
        FakeBubblewrapSandbox failedResume =
                new FakeBubblewrapSandbox(restored, new FakeLinuxHost());
        failedResume.failNextExec = true;
        assertThrows(Exception.class, failedResume::start);
        failedResume.cleanupAfterStartFailure();
        assertTrue(Files.isDirectory(Path.of(firstWorkdir)));
        assertEquals("hash-v1", restored.getWorkspaceProjectionHash());
        assertTrue(restored.isWorkspaceRootReady());

        // 4. If host directory disappears externally, next start allocates a new dir and hydrates
        //    from the saved snapshot.
        client.delete(resumed);
        assertFalse(Files.exists(Path.of(firstWorkdir)));
        assertNull(restored.getHostWorkdir());

        FakeBubblewrapSandbox recovered = new FakeBubblewrapSandbox(restored, new FakeLinuxHost());
        recovered.start();
        assertNotNull(restored.getHostWorkdir());
        assertEquals(1, recovered.hydrateCalls, "Missing host dir must hydrate from snapshot");
        client.delete(recovered);
        assertNull(restored.getHostWorkdir());

        // 5. Failed fresh start cleans up only the newly allocated host directory.
        BubblewrapSandboxState failFreshState = newState(tempDir);
        FakeBubblewrapSandbox failFresh =
                new FakeBubblewrapSandbox(failFreshState, new FakeLinuxHost());
        failFresh.failSetup = true;
        assertThrows(Exception.class, failFresh::start);
        String allocatedDuringFailedStart = failFreshState.getSandboxRootDir();
        assertNotNull(allocatedDuringFailedStart);
        assertTrue(Files.exists(Path.of(allocatedDuringFailedStart)));
        failFresh.cleanupAfterStartFailure();
        assertFalse(Files.exists(Path.of(allocatedDuringFailedStart)));
        assertNull(failFreshState.getHostWorkdir());
    }

    @Test
    void fileTransferValidatesWorkspaceBoundariesAndMapsExitCodes(@TempDir Path tempDir)
            throws Exception {
        BubblewrapSandboxState state = newState(tempDir);
        FakeBubblewrapSandbox sandbox = new FakeBubblewrapSandbox(state, new FakeLinuxHost());
        sandbox.start();

        assertTrue(sandbox.supportsFileTransfer("notes/todo.txt"));
        assertTrue(sandbox.supportsFileTransfer("/workspace/notes/todo.txt"));
        assertFalse(sandbox.supportsFileTransfer("/workspace"));
        assertFalse(sandbox.supportsFileTransfer("/etc/passwd"));
        assertFalse(sandbox.supportsFileTransfer("../escape.txt"));

        byte[] payload = new byte[] {0, 1, 2, (byte) 0xFF, 42};
        sandbox.uploadFile("bin/data.raw", payload);
        assertArrayEquals(payload, sandbox.downloadFile("/workspace/bin/data.raw"));

        sandbox.nextFileReadExitCode = 66;
        SandboxException.SandboxRuntimeException notFound =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> sandbox.downloadFile("missing.txt"));
        assertEquals(SandboxErrorCode.EXEC_NONZERO, notFound.getErrorCode());

        sandbox.nextFileReadExitCode = 65;
        SandboxException.SandboxRuntimeException escaped =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> sandbox.downloadFile("symlink.txt"));
        assertEquals(SandboxErrorCode.INVALID_MANIFEST_PATH, escaped.getErrorCode());
    }

    @Test
    void realSubprocessOutputDrainingAndTimeoutTermination(@TempDir Path tempDir) throws Exception {
        BubblewrapSandboxState state = newState(tempDir);
        BubblewrapSandbox realRunner = new BubblewrapSandbox(state, new FakeLinuxHost());

        String javaBin =
                Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath().toString();

        // 1. Verify stream draining and truncation without deadlocking the child writer.
        ProcessResult truncated = realRunner.runProcess(List.of(javaBin, "-version"), null, 15, 8);
        assertFalse(truncated.timedOut());
        assertEquals(0, truncated.exitCode());
        assertTrue(truncated.truncated());

        // 2. Verify timeout terminates a long-sleeping child process tree cleanly.
        Path sleeperSource = tempDir.resolve("Sleeper.java");
        Files.writeString(
                sleeperSource,
                "public class Sleeper { public static void main(String[] a) throws Exception {"
                        + " Thread.sleep(30000); } }");
        ProcessResult timedOut =
                realRunner.runProcess(List.of(javaBin, sleeperSource.toString()), null, 1, 1024);
        assertTrue(timedOut.timedOut());
    }

    @Test
    void rebindsRemoteSnapshotOnDeserialize() throws Exception {
        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        RemoteSnapshotClient oldRemote = new NoopRemoteSnapshotClient(false);
        RemoteSnapshotClient newRemote = new NoopRemoteSnapshotClient(true);

        Sandbox sandbox =
                client.create(
                        new WorkspaceSpec(),
                        new RemoteSnapshotSpec(oldRemote),
                        new BubblewrapSandboxClientOptions());
        String json = client.serializeState(sandbox.getState());
        SandboxState rebound = client.deserializeState(json, new RemoteSnapshotSpec(newRemote));

        RemoteSandboxSnapshot snap =
                assertInstanceOf(RemoteSandboxSnapshot.class, rebound.getSnapshot());
        assertTrue(snap.isRestorable());
    }

    @Test
    void liveLinuxBubblewrapIntegrationWhenAvailable(@TempDir Path tempDir) throws Exception {
        boolean isLinux =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
        Assumptions.assumeTrue(isLinux, "Bubblewrap live integration runs on Linux hosts only");

        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        BubblewrapSandboxClientOptions options =
                new BubblewrapSandboxClientOptions().hostBaseDir(tempDir.toString());
        try (BubblewrapSandbox sandbox =
                (BubblewrapSandbox) client.create(new WorkspaceSpec(), null, options)) {
            try {
                sandbox.start();
            } catch (SandboxException.SandboxConfigurationException e) {
                Assumptions.assumeTrue(false, "Skipping live bwrap test: " + e.getMessage());
            }

            ExecResult res =
                    sandbox.exec(
                            RuntimeContext.empty(),
                            "printf 'hello-bwrap' > /workspace/msg.txt && cat /workspace/msg.txt",
                            15);
            assertEquals("hello-bwrap", res.stdout());
            assertArrayEquals(
                    "hello-bwrap".getBytes(StandardCharsets.UTF_8),
                    sandbox.downloadFile("msg.txt"));
        }
    }

    private static BubblewrapSandboxState newState(Path tempDir) {
        BubblewrapSandboxClient client = new BubblewrapSandboxClient();
        Sandbox sandbox =
                client.create(
                        new WorkspaceSpec(),
                        null,
                        new BubblewrapSandboxClientOptions()
                                .hostBaseDir(tempDir.resolve("bwrap-base").toString()));
        return (BubblewrapSandboxState) sandbox.getState();
    }

    private static void assertContainsSequence(List<String> list, String... seq) {
        outer:
        for (int i = 0; i <= list.size() - seq.length; i++) {
            for (int j = 0; j < seq.length; j++) {
                if (!seq[j].equals(list.get(i + j))) {
                    continue outer;
                }
            }
            return;
        }
        throw new AssertionError("Expected sequence " + List.of(seq) + " in argv: " + list);
    }

    private static class FakeLinuxHost implements HostEnvironment {
        final Set<String> dirs = new HashSet<>();
        final Map<String, String> symlinks = new HashMap<>();

        @Override
        public String osName() {
            return "Linux";
        }

        @Override
        public boolean pathExists(String path) {
            return dirs.contains(path) || symlinks.containsKey(path);
        }

        @Override
        public boolean isSymbolicLink(String path) {
            return symlinks.containsKey(path);
        }

        @Override
        public String readSymbolicLink(String path) {
            return symlinks.get(path);
        }
    }

    private static final class FakeBubblewrapSandbox extends BubblewrapSandbox {
        final Map<String, byte[]> files = new HashMap<>();
        List<String> lastExecArgv;
        byte[] lastExecStdin;
        boolean failSetup;
        boolean failNextExec;
        int nextFileReadExitCode = 0;
        int hydrateCalls = 0;

        FakeBubblewrapSandbox(BubblewrapSandboxState state, HostEnvironment hostEnv) {
            super(state, hostEnv);
        }

        @Override
        ProcessResult runProcess(
                List<String> argv, byte[] stdinBytes, int timeoutSeconds, int maxCaptureBytes)
                throws IOException {
            if (argv.size() == 2 && "--version".equals(argv.get(1))) {
                if (argv.get(0).contains("nonexistent")) {
                    throw new IOException("No such file or directory");
                }
                return new ProcessResult(0, "bubblewrap 0.10.0\n", "", false, false);
            }
            int sep = argv.indexOf("--");
            List<String> inner = sep >= 0 ? argv.subList(sep + 1, argv.size()) : argv;
            if (!inner.isEmpty() && "mkdir".equals(inner.get(0)) && failSetup) {
                return new ProcessResult(1, "", "mkdir failed", false, false);
            }
            if (failNextExec) {
                failNextExec = false;
                return new ProcessResult(2, "", "probe transport error", false, false);
            }
            this.lastExecArgv = new ArrayList<>(argv);
            this.lastExecStdin = stdinBytes;
            return new ProcessResult(0, "ok", "", false, false);
        }

        @Override
        RawProcessResult runRawProcess(List<String> argv, byte[] stdinBytes, int timeoutSeconds) {
            int sep = argv.indexOf("--");
            List<String> inner = sep >= 0 ? argv.subList(sep + 1, argv.size()) : argv;
            if (!inner.isEmpty() && "tar".equals(inner.get(0))) {
                if (inner.contains("-cf")) {
                    return new RawProcessResult(
                            0, "fake-tar-archive".getBytes(StandardCharsets.UTF_8), "", false);
                }
                if (inner.contains("-xpf")) {
                    hydrateCalls++;
                    return new RawProcessResult(0, new byte[0], "", false);
                }
            }
            // File transfer scripts pass sandboxPath at inner[4].
            String sandboxPath = inner.size() > 4 ? inner.get(4) : "";
            if (stdinBytes != null) {
                files.put(sandboxPath, stdinBytes);
                return new RawProcessResult(0, new byte[0], "", false);
            }
            if (nextFileReadExitCode != 0) {
                int code = nextFileReadExitCode;
                nextFileReadExitCode = 0;
                return new RawProcessResult(code, new byte[0], "file error", false);
            }
            byte[] stored = files.get(sandboxPath);
            if (stored == null) {
                return new RawProcessResult(66, new byte[0], "", false);
            }
            return new RawProcessResult(0, stored, "", false);
        }
    }

    private static final class NoopRemoteSnapshotClient implements RemoteSnapshotClient {
        private final boolean existsResult;

        NoopRemoteSnapshotClient(boolean existsResult) {
            this.existsResult = existsResult;
        }

        @Override
        public void upload(String snapshotId, InputStream archive) {}

        @Override
        public InputStream download(String snapshotId) {
            return InputStream.nullInputStream();
        }

        @Override
        public boolean exists(String snapshotId) {
            return existsResult;
        }
    }
}
