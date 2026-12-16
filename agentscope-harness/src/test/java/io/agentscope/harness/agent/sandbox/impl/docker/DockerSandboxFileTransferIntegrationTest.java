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
package io.agentscope.harness.agent.sandbox.impl.docker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real end-to-end round-trip of {@code docker cp} based file transfer against a live Docker
 * daemon.
 *
 * <p>These tests create a short-lived alpine container and prove that a binary blob larger than
 * 1 MB survives upload → download bit-for-bit, and that path handling (spaces, relative and
 * absolute forms) behaves correctly. They require a reachable Docker daemon.
 *
 * <p>Gated by the {@code -Ddocker.it=true} system property so CI without a usable Docker
 * environment stays green by default:
 *
 * <pre>{@code
 * mvn -pl agentscope-harness -Ddocker.it=true -Dtest=DockerSandboxFileTransferIntegrationTest test
 * }</pre>
 */
@EnabledIfSystemProperty(named = "docker.it", matches = "true")
class DockerSandboxFileTransferIntegrationTest {

    /** Image must provide {@code tar} and a running shell; alpine is small and sufficient. */
    private static final String TEST_IMAGE = "alpine:latest";

    private DockerSandbox sandbox;

    @TempDir Path hostDirectory;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(dockerDaemonReachable(), "Docker daemon is not reachable");

        DockerSandboxState state = new DockerSandboxState();
        state.setSessionId("it-" + Long.toHexString(System.nanoTime()));
        state.setContainerId(""); // empty → force a fresh container on start()
        state.setWorkspaceRoot("/workspace");
        state.setImage(TEST_IMAGE);
        state.setContainerOwned(true);
        state.setWorkspaceSpec(new WorkspaceSpec());

        sandbox = new DockerSandbox(state);
        sandbox.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sandbox != null) {
            sandbox.shutdown();
        }
    }

    @Test
    void uploadsAndDownloadsBinaryLargerThanOneMegabyteBitForBit() throws Exception {
        // 1.25 MiB of pseudo-random bytes — not compressible, exercises raw byte round-trip.
        byte[] payload = new byte[1_250_000];
        new Random(42L).nextBytes(payload);

        String path = "/workspace/blob/roundtrip.bin";
        assertTrue(sandbox.supportsFileTransfer(path));

        sandbox.uploadFile(path, payload);
        byte[] downloaded = sandbox.downloadFile(path);

        assertArrayEquals(payload, downloaded, "uploaded and downloaded bytes must be identical");
    }

    @Test
    void streamsLargeBinaryFileWithoutClosingCallerStreamsAndKeepsUploadMode() throws Exception {
        Path source = hostDirectory.resolve("large.bin");
        Random random = new Random(42L);
        byte[] buffer = new byte[64 * 1024];
        try (OutputStream output = Files.newOutputStream(source)) {
            for (int block = 0; block < 256; block++) {
                random.nextBytes(buffer);
                output.write(buffer);
            }
        }
        MessageDigest expected = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new DigestInputStream(Files.newInputStream(source), expected)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        AtomicBoolean inputClosed = new AtomicBoolean();
        String path = "/workspace/streaming/large \"file\".bin";
        try (InputStream input =
                new FilterInputStream(Files.newInputStream(source)) {
                    @Override
                    public void close() throws IOException {
                        inputClosed.set(true);
                        super.close();
                    }
                }) {
            sandbox.uploadFile(path, input, Files.size(source));
            assertFalse(inputClosed.get());
        }
        MessageDigest actual = MessageDigest.getInstance("SHA-256");
        AtomicBoolean outputClosed = new AtomicBoolean();
        int[] flushes = {0};
        try (OutputStream output =
                new FilterOutputStream(
                        new DigestOutputStream(OutputStream.nullOutputStream(), actual)) {
                    @Override
                    public void write(byte[] bytes, int offset, int length) throws IOException {
                        out.write(bytes, offset, length);
                    }

                    @Override
                    public void flush() throws IOException {
                        flushes[0]++;
                        super.flush();
                    }

                    @Override
                    public void close() throws IOException {
                        outputClosed.set(true);
                        super.close();
                    }
                }) {
            sandbox.downloadFile(path, output);
            assertFalse(outputClosed.get());
            assertEquals(0, flushes[0]);
        }
        assertArrayEquals(expected.digest(), actual.digest());
        assertEquals(
                "644",
                sandbox.exec(
                                RuntimeContext.empty(),
                                "stat -c '%a' '/workspace/streaming/large \"file\".bin'",
                                10)
                        .stdout()
                        .trim());
    }

    @Test
    void filesystemWriteUploadsOverExclusivePlaceholder() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(sandbox);
        String markerPath = "/workspace/queue-entry.ready";
        String path = "/workspace/queue-claim.txt";

        WriteResult marker = filesystem.write(RuntimeContext.empty(), markerPath, "");
        ExecuteResponse markerCheck =
                filesystem.execute(
                        RuntimeContext.empty(),
                        "test -f " + markerPath + " && test ! -s " + markerPath,
                        10);
        WriteResult first = filesystem.write(RuntimeContext.empty(), path, "original");
        WriteResult second = filesystem.write(RuntimeContext.empty(), path, "replacement");
        ReadResult read = filesystem.read(RuntimeContext.empty(), path, 0, 10);

        assertTrue(marker.isSuccess(), "empty marker must keep its shell-created placeholder");
        assertEquals(0, markerCheck.exitCode(), "the ready marker must remain empty");
        assertTrue(first.isSuccess(), "upload must replace the shell-created empty placeholder");
        assertFalse(second.isSuccess(), "a second create-only write must fail");
        assertEquals("original", read.fileData().content());
    }

    @Test
    void relativePathCreatesNestedDirectoriesAndRoundTrips() throws Exception {
        byte[] payload = "relative-under-workspace".getBytes();

        // Relative path — resolveContainerPath prefixes the workspace root.
        String path = "deep/nested/folder/notes/report.txt";
        sandbox.uploadFile(path, payload);
        byte[] downloaded = sandbox.downloadFile(path);

        assertArrayEquals(payload, downloaded);
    }

    @Test
    void pathWithSpacesAndQuoteCharactersRoundTrips() throws Exception {
        byte[] payload = "space and quote handling".getBytes();

        String path = "/workspace/my report file/with \"quotes\" and spaces.bin";
        sandbox.uploadFile(path, payload);
        byte[] downloaded = sandbox.downloadFile(path);

        assertArrayEquals(payload, downloaded);
    }

    @Test
    void absoluteProjectedPathRoundTrips() throws Exception {
        byte[] payload = "absolute path payload".getBytes();

        String path = "/workspace/top-level.bin";
        sandbox.uploadFile(path, payload);
        byte[] downloaded = sandbox.downloadFile(path);

        assertArrayEquals(payload, downloaded);
    }

    @Test
    void uploadWithLeadingDotSlashIsAccepted() throws Exception {
        byte[] payload = "dot-slash prefix".getBytes();

        // resolveContainerPath strips leading "./" segments.
        String path = "./relative/dot-file.txt";
        sandbox.uploadFile(path, payload);
        byte[] downloaded = sandbox.downloadFile(path);

        assertArrayEquals(payload, downloaded);
    }

    @Test
    void downloadOfMissingFileFailsWithSandboxRuntimeException() {
        // docker cp of a nonexistent source exits non-zero → runDockerCliBlocking throws.
        assertThrows(Exception.class, () -> sandbox.downloadFile("/workspace/does-not-exist.bin"));
    }

    @Test
    void transfersLeaveNoTempFilesBehind() throws Exception {
        Path tempDir = Path.of(System.getProperty("java.io.tmpdir"));
        byte[] payload = "cleanup check".getBytes();

        // Successful upload + download, plus a failing download (non-zero docker exit) must
        // all clean up their scratch files via the finally blocks.
        sandbox.uploadFile("/workspace/cleanup/ok.bin", payload);
        sandbox.downloadFile("/workspace/cleanup/ok.bin");
        assertThrows(Exception.class, () -> sandbox.downloadFile("/workspace/cleanup/missing.bin"));

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tempDir)) {
            boolean leftover =
                    StreamSupport.stream(stream.spliterator(), false)
                            .anyMatch(
                                    p -> {
                                        String name = p.getFileName().toString();
                                        return name.startsWith("agentscope-docker-upload-")
                                                || name.startsWith("agentscope-docker-download-");
                                    });
            assertFalse(leftover, "docker cp scratch files must be removed");
        }
    }

    @Test
    void supportsFileTransferRejectsRootAndOutsideWorkspace() {
        assertFalse(sandbox.supportsFileTransfer("/workspace"));
        assertFalse(sandbox.supportsFileTransfer("/workspace/"));
        assertFalse(sandbox.supportsFileTransfer("/etc/passwd"));
        assertFalse(sandbox.supportsFileTransfer("/workspace/../etc/passwd"));
        assertTrue(sandbox.supportsFileTransfer("/workspace/a.txt"));
        assertTrue(sandbox.supportsFileTransfer("a.txt"));
    }

    @Test
    void workspaceRootSlashAllowsWholeFilesystem() throws Exception {
        // A second sandbox whose workspace root is "/" — every path is in scope.
        DockerSandbox other = null;
        try {
            DockerSandboxState rootState = new DockerSandboxState();
            rootState.setSessionId("it-root-" + Long.toHexString(System.nanoTime()));
            rootState.setContainerId("");
            rootState.setWorkspaceRoot("/");
            rootState.setImage(TEST_IMAGE);
            rootState.setContainerOwned(true);
            rootState.setWorkspaceSpec(new WorkspaceSpec());

            other = new DockerSandbox(rootState);
            other.start();

            String path = "/tmp/root-workspace-check.bin";
            assertTrue(other.supportsFileTransfer(path), "root workspace must accept /tmp path");
            byte[] payload = "root workspace".getBytes();
            other.uploadFile(path, payload);
            assertArrayEquals(payload, other.downloadFile(path));
        } finally {
            if (other != null) {
                other.shutdown();
            }
        }
    }

    /** Whether the current test process can reach a live Docker daemon. */
    private static boolean dockerDaemonReachable() {
        try {
            Process process =
                    new ProcessBuilder("docker", "version", "--format", "{{.Server.Version}}")
                            .inheritIO()
                            .redirectErrorStream(true)
                            .start();
            boolean exited = process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
            return exited && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
