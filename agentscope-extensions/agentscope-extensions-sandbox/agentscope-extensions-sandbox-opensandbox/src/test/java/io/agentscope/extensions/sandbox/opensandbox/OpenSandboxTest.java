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
package io.agentscope.extensions.sandbox.opensandbox;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.BindMountEntry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class OpenSandboxTest {
    @Test
    void startCreatesWhenStateHasNoId() throws Exception {
        Fixture fixture = fixture();

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.createCalls);
        assertEquals("created-id", fixture.state.getSandboxId());
    }

    @Test
    void repeatedStartReusesConnectedHandle() throws Exception {
        Fixture fixture = fixture();

        fixture.sandbox.start();
        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.createCalls);
    }

    @Test
    void failedWorkspaceSetupClosesAndReclaimsCreatedSandbox() throws Exception {
        Fixture fixture = fixture();
        fixture.sdk.handle.nextResult = new ExecResult(9, "", "mkdir failed", false);

        assertThrows(SandboxException.WorkspaceStartException.class, fixture.sandbox::start);

        assertEquals(1, fixture.sdk.handle.closeCalls);
        fixture.sandbox.cleanupAfterStartFailure();
        assertEquals(List.of("created-id"), fixture.sdk.killedIds);
        assertNull(fixture.state.getSandboxId());
        assertFalse(fixture.state.isWorkspaceRootReady());
        assertNull(fixture.state.getWorkspaceProjectionHash());
        assertNull(fixture.state.getProjectedWorkspacePaths());
    }

    @Test
    void cleanupAfterStartFailureDoesNotKillPreexistingSandbox() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("retained");
        fixture.sdk.connectFailure = new IOException("connect failed");

        assertThrows(IOException.class, fixture.sandbox::start);
        fixture.sandbox.cleanupAfterStartFailure();

        assertTrue(fixture.sdk.killedIds.isEmpty());
        assertEquals("retained", fixture.state.getSandboxId());
    }

    @Test
    void ownedResumeRenewsProviderTimeout() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("retained");
        fixture.state.setSandboxTimeoutSeconds(900);

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.connectCalls);
        assertEquals(List.of(Duration.ofSeconds(900)), fixture.sdk.handle.renewedTimeouts);
    }

    @Test
    void nonOwnedResumeDoesNotRenewProviderTimeout() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("external");
        fixture.state.setSandboxOwned(false);

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.connectCalls);
        assertTrue(fixture.sdk.handle.renewedTimeouts.isEmpty());
    }

    @Test
    void nonOwnedSandboxNotFoundDoesNotRecreate() {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("external");
        fixture.state.setSandboxOwned(false);
        fixture.sdk.connectFailure = new NotFoundException();

        assertThrows(NotFoundException.class, fixture.sandbox::start);

        assertEquals(0, fixture.sdk.createCalls);
        assertEquals("external", fixture.state.getSandboxId());
    }

    @Test
    void nonOwnedSandboxWithoutIdDoesNotCreate() {
        Fixture fixture = fixture();
        fixture.state.setSandboxId(null);
        fixture.state.setSandboxOwned(false);

        assertThrows(SandboxException.SandboxConfigurationException.class, fixture.sandbox::start);

        assertEquals(0, fixture.sdk.createCalls);
        assertNull(fixture.state.getSandboxId());
    }

    @Test
    void createDoesNotRenewProviderTimeout() throws Exception {
        Fixture fixture = fixture();

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.createCalls);
        assertTrue(fixture.sdk.handle.renewedTimeouts.isEmpty());
    }

    @Test
    void renewFailureClosesConnectedHandle() {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("retained");
        fixture.sdk.handle.renewFailure = new IOException("renew failed");

        assertThrows(IOException.class, fixture.sandbox::start);

        assertEquals(1, fixture.sdk.handle.closeCalls);
        assertEquals(0, fixture.sdk.createCalls);
    }

    @Test
    void notFoundFromRenewDoesNotRecreateSandbox() {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("retained");
        fixture.sdk.handle.renewFailure = new NotFoundException();

        assertThrows(NotFoundException.class, fixture.sandbox::start);

        assertEquals(1, fixture.sdk.connectCalls);
        assertEquals(0, fixture.sdk.createCalls);
        assertEquals("retained", fixture.state.getSandboxId());
    }

    @Test
    void startRecreatesOnlyAfterExplicitNotFound() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("gone");
        fixture.sdk.connectFailure = new NotFoundException();

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.connectCalls);
        assertEquals(1, fixture.sdk.createCalls);
        assertEquals("created-id", fixture.state.getSandboxId());
    }

    @Test
    void recreateAfterNotFoundClearsProjectionMetadata() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("gone");
        fixture.state.setWorkspaceProjectionHash("projection-hash");
        fixture.state.setProjectedWorkspacePaths(List.of("skills/tool.md"));
        fixture.sdk.connectFailure = new NotFoundException();

        fixture.sandbox.start();

        assertNull(fixture.state.getWorkspaceProjectionHash());
        assertNull(fixture.state.getProjectedWorkspacePaths());
    }

    @Test
    void blankSandboxIdCreatesInsteadOfConnecting() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId(" ");

        fixture.sandbox.start();

        assertEquals(1, fixture.sdk.createCalls);
        assertEquals(0, fixture.sdk.connectCalls);
    }

    @Test
    void startDoesNotRecreateAfterConnectionFailure() {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("temporarily-unreachable");
        fixture.sdk.connectFailure = new IOException("timeout");

        assertThrows(Exception.class, fixture.sandbox::start);
        assertEquals(0, fixture.sdk.createCalls);
    }

    @Test
    void shutdownKillsOwnedSandboxByIdAfterHandleWasClosed() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setWorkspaceProjectionHash("projection-hash");
        fixture.state.setProjectedWorkspacePaths(List.of("skills/tool.md"));
        fixture.sandbox.start();

        fixture.sandbox.stop();
        fixture.sandbox.shutdown();

        assertEquals(1, fixture.sdk.handle.closeCalls);
        assertEquals(List.of("created-id"), fixture.sdk.killedIds);
        assertNull(fixture.state.getSandboxId());
        assertFalse(fixture.state.isWorkspaceRootReady());
        assertNull(fixture.state.getWorkspaceProjectionHash());
        assertNull(fixture.state.getProjectedWorkspacePaths());
    }

    @Test
    void shutdownIsIdempotentAndDoesNotKillUnownedSandbox() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSandboxId("external-id");
        fixture.state.setSandboxOwned(false);

        fixture.sandbox.start();
        fixture.sandbox.shutdown();
        fixture.sandbox.shutdown();

        assertTrue(fixture.sdk.killedIds.isEmpty());
        assertEquals(1, fixture.sdk.handle.closeCalls);
    }

    @Test
    void repeatedShutdownKillsOwnedSandboxOnlyOnce() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();

        fixture.sandbox.shutdown();
        fixture.sandbox.shutdown();

        assertEquals(List.of("created-id"), fixture.sdk.killedIds);
    }

    @Test
    void shutdownWithoutSandboxIdDoesNothing() throws Exception {
        Fixture fixture = fixture();

        fixture.sandbox.shutdown();

        assertTrue(fixture.sdk.killedIds.isEmpty());
        assertEquals(0, fixture.sdk.handle.closeCalls);
    }

    @Test
    void shutdownPropagatesKillFailureWhenHandleAlreadyClosed() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        fixture.sandbox.stop();
        fixture.sdk.killFailure = new IOException("kill failed");

        Exception failure = assertThrows(Exception.class, fixture.sandbox::shutdown);

        assertEquals("kill failed", failure.getMessage());
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void shutdownPreservesCloseFailureAndSuppressesKillFailure() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        IOException closeFailure = new IOException("close failed");
        fixture.sdk.handle.closeFailure = closeFailure;
        fixture.sdk.killFailure = new IOException("kill failed");

        Exception failure = assertThrows(Exception.class, fixture.sandbox::shutdown);

        assertEquals(closeFailure, failure);
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("kill failed", failure.getSuppressed()[0].getMessage());
    }

    @Test
    void nonZeroExecUsesHarnessExceptionContract() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        fixture.sdk.handle.nextResult = new ExecResult(7, "out", "bad", false);

        SandboxException.ExecException error =
                assertThrows(
                        SandboxException.ExecException.class,
                        () -> fixture.sandbox.exec(null, "false", 5));

        assertEquals(7, error.getExitCode());
        assertEquals("out", error.getStdout());
        assertEquals("bad", error.getStderr());
    }

    @Test
    void nativeFileTransferCreatesParentAndPreservesBinaryBytes() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        byte[] bytes = new byte[] {0, 1, 2, (byte) 255};

        fixture.sandbox.uploadFile("/workspace/nested/data.bin", bytes);

        assertArrayEquals(bytes, fixture.sandbox.downloadFile("/workspace/nested/data.bin"));
        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("mkdir -p")));
    }

    @Test
    void hydrateUploadsTarExtractsAndCleansTemporaryFile() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();

        fixture.sandbox.hydrateWorkspace(new ByteArrayInputStream(new byte[] {1, 2, 3}));

        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("tar -xpf")));
        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("rm -f")));
    }

    @Test
    void persistDownloadsTarAndCleansTemporaryFile() throws Exception {
        Fixture fixture = fixture();
        byte[] archive = new byte[] {4, 5, 6};
        fixture.sdk.handle.defaultReadBytes = archive;
        fixture.sandbox.start();

        byte[] persisted;
        try (InputStream input = fixture.sandbox.persistWorkspace()) {
            persisted = input.readAllBytes();
        }

        assertArrayEquals(archive, persisted);
        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("tar -cf")));
        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("rm -f")));
    }

    @Test
    void persistUsesFreshTemporaryArchivePath() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();

        try (InputStream ignored = fixture.sandbox.persistWorkspace()) {
            // Archive contents are irrelevant; the generated path is the contract under test.
        }
        String first = temporaryArchivePath(fixture.sdk.handle.commands);
        fixture.sdk.handle.commands.clear();

        try (InputStream ignored = fixture.sandbox.persistWorkspace()) {
            // The second operation must not reuse the first operation's path.
        }
        String second = temporaryArchivePath(fixture.sdk.handle.commands);

        assertFalse(first.equals(second));
        assertTrue(first.startsWith("/tmp/agentscope-persist-"));
        assertTrue(second.startsWith("/tmp/agentscope-persist-"));
    }

    @Test
    void persistExcludesBindMountContent() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        fixture.state.getWorkspaceSpec().getEntries().put("cache", new BindMountEntry());

        try (InputStream ignored = fixture.sandbox.persistWorkspace()) {
            // Archive contents are irrelevant; the tar command is the contract under test.
        }

        assertTrue(
                fixture.sdk.handle.commands.stream()
                        .anyMatch(command -> command.contains("--exclude=./cache")));
    }

    @Test
    void persistHandlesUnknownSessionAndConcurrentStopDuringReadClose() throws Exception {
        Fixture fixture = fixture();
        fixture.state.setSessionId(null);
        fixture.sandbox.start();
        fixture.sdk.handle.readCloseAction = fixture.sandbox::stop;

        try (InputStream ignored = fixture.sandbox.persistWorkspace()) {
            // Reading materializes the remote stream before the handle is concurrently closed.
        }

        assertEquals(1, fixture.sdk.handle.closeCalls);
        assertTrue(
                fixture.sdk.handle.commands.stream()
                        .anyMatch(command -> command.contains("agentscope-persist-")));
    }

    @Test
    void cleanupFailureDoesNotMaskSuccessfulHydration() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        fixture.sdk.handle.failCommandContains = "rm -f";

        fixture.sandbox.hydrateWorkspace(new ByteArrayInputStream(new byte[] {1}));

        assertTrue(fixture.sdk.handle.commands.stream().anyMatch(c -> c.contains("tar -xpf")));
    }

    @Test
    void transferValidationAndShellQuotingCoverEdgePaths() throws Exception {
        Fixture fixture = fixture();

        assertFalse(fixture.sandbox.supportsFileTransfer(null));
        assertFalse(fixture.sandbox.supportsFileTransfer("relative"));
        assertTrue(fixture.sandbox.supportsFileTransfer("/absolute"));
        assertThrows(
                IllegalArgumentException.class,
                () -> fixture.sandbox.uploadFile("relative", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> fixture.sandbox.downloadFile(null));
        assertThrows(
                NullPointerException.class,
                () -> fixture.sandbox.uploadFile("/workspace/file", null));
        assertThrows(
                SandboxException.SandboxRuntimeException.class,
                () -> fixture.sandbox.downloadFile("/workspace/file"));

        fixture.sandbox.start();
        fixture.sandbox.uploadFile("/root-file", new byte[] {2});
        fixture.sandbox.uploadFile("/workspace/o'hara/file", new byte[] {1});

        assertTrue(
                fixture.sdk.handle.commands.stream()
                        .anyMatch(command -> command.contains("'\"'\"'")));
    }

    @Test
    void destroyWorkspaceUsesRootDirectoryAsWorkingDirectory() throws Exception {
        OpenSandboxState state = state();
        RecordingSdk sdk = new RecordingSdk();
        ExposedOpenSandbox sandbox =
                new ExposedOpenSandbox(state, new OpenSandboxClientOptions(), sdk);
        sandbox.start();

        sandbox.destroyWorkspace();

        assertTrue(sdk.handle.commands.stream().anyMatch(c -> c.startsWith("rm -rf")));
        assertEquals(
                "/", sdk.handle.workingDirectories.get(sdk.handle.workingDirectories.size() - 1));
    }

    @Test
    void workspaceSetupRunsMkdirFromRootDirectory() throws Exception {
        Fixture fixture = fixture();

        fixture.sandbox.start();

        int mkdirIndex = indexOfCommandStartingWith(fixture.sdk.handle.commands, "mkdir -p");
        assertTrue(mkdirIndex >= 0);
        assertEquals("/", fixture.sdk.handle.workingDirectories.get(mkdirIndex));
    }

    @Test
    void hydrationRunsWorkspaceMkdirFromRootDirectory() throws Exception {
        Fixture fixture = fixture();
        fixture.sandbox.start();
        fixture.sdk.handle.commands.clear();
        fixture.sdk.handle.workingDirectories.clear();

        fixture.sandbox.hydrateWorkspace(new ByteArrayInputStream(new byte[] {1}));

        int mkdirIndex = indexOfCommandStartingWith(fixture.sdk.handle.commands, "mkdir -p");
        assertTrue(mkdirIndex >= 0);
        assertEquals("/", fixture.sdk.handle.workingDirectories.get(mkdirIndex));
    }

    private static int indexOfCommandStartingWith(List<String> commands, String prefix) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static Fixture fixture() {
        OpenSandboxState state = state();
        RecordingSdk sdk = new RecordingSdk();
        return new Fixture(state, sdk, new OpenSandbox(state, new OpenSandboxClientOptions(), sdk));
    }

    private static OpenSandboxState state() {
        OpenSandboxState state = new OpenSandboxState();
        state.setSessionId("session-1");
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.setRoot("/workspace");
        state.setWorkspaceSpec(workspace);
        return state;
    }

    private static String temporaryArchivePath(List<String> commands) {
        Pattern pattern = Pattern.compile("-cf '([^']+)'");
        for (int i = commands.size() - 1; i >= 0; i--) {
            Matcher matcher = pattern.matcher(commands.get(i));
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        throw new AssertionError("No tar archive command found");
    }

    private record Fixture(OpenSandboxState state, RecordingSdk sdk, OpenSandbox sandbox) {}

    private static final class NotFoundException extends Exception {}

    private static final class RecordingSdk implements OpenSandboxSdk {
        private int createCalls;
        private int connectCalls;
        private Exception connectFailure;
        private Exception killFailure;
        private final List<String> killedIds = new ArrayList<>();
        private final RecordingHandle handle = new RecordingHandle();

        @Override
        public Handle create(OpenSandboxState state, OpenSandboxClientOptions options) {
            createCalls++;
            return handle;
        }

        @Override
        public Handle connect(String sandboxId, OpenSandboxClientOptions options) throws Exception {
            connectCalls++;
            if (connectFailure != null) throw connectFailure;
            return handle;
        }

        @Override
        public void kill(String sandboxId, OpenSandboxClientOptions options) throws Exception {
            if (killFailure != null) throw killFailure;
            killedIds.add(sandboxId);
        }

        @Override
        public boolean isNotFound(Throwable error) {
            return error instanceof NotFoundException;
        }
    }

    private static final class RecordingHandle implements OpenSandboxSdk.Handle {
        private final List<String> commands = new ArrayList<>();
        private final List<String> workingDirectories = new ArrayList<>();
        private final Map<String, byte[]> files = new HashMap<>();
        private byte[] defaultReadBytes;
        private ExecResult nextResult = new ExecResult(0, "", "", false);
        private String failCommandContains;
        private Exception closeFailure;
        private Exception renewFailure;
        private ThrowingRunnable readCloseAction;
        private int closeCalls;
        private final List<Duration> renewedTimeouts = new ArrayList<>();

        @Override
        public String id() {
            return "created-id";
        }

        @Override
        public ExecResult exec(String command, String workingDirectory, int timeoutSeconds)
                throws Exception {
            commands.add(command);
            workingDirectories.add(workingDirectory);
            if (failCommandContains != null && command.contains(failCommandContains)) {
                throw new IOException("command failed");
            }
            ExecResult result = nextResult;
            nextResult = new ExecResult(0, "", "", false);
            return result;
        }

        @Override
        public InputStream read(String absolutePath) {
            byte[] content =
                    files.getOrDefault(
                            absolutePath,
                            defaultReadBytes == null ? new byte[0] : defaultReadBytes);
            return new ByteArrayInputStream(content) {
                @Override
                public void close() throws IOException {
                    super.close();
                    if (readCloseAction != null) {
                        try {
                            readCloseAction.run();
                        } catch (Exception e) {
                            throw new IOException(e);
                        }
                    }
                }
            };
        }

        @Override
        public void write(String absolutePath, byte[] content) {
            files.put(absolutePath, content.clone());
        }

        @Override
        public void renew(Duration timeout) throws Exception {
            if (renewFailure != null) throw renewFailure;
            renewedTimeouts.add(timeout);
        }

        @Override
        public void close() throws Exception {
            closeCalls++;
            if (closeFailure != null) throw closeFailure;
        }
    }

    private static final class ExposedOpenSandbox extends OpenSandbox {
        private ExposedOpenSandbox(
                OpenSandboxState state, OpenSandboxClientOptions options, OpenSandboxSdk sdk) {
            super(state, options, sdk);
        }

        private void destroyWorkspace() throws Exception {
            doDestroyWorkspace();
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
