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
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest
    @ValueSource(ints = {0, 524288, 524289, 5242880})
    void commandOutputCompletesWithAccurateTruncation(int bytes) {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(sandbox);

        for (int status : List.of(0, 7)) {
            ExecuteResponse result =
                    filesystem.execute(
                            RuntimeContext.empty(),
                            "head -c " + bytes + " /dev/zero | tr '\\000' x; exit " + status,
                            10);

            assertEquals(status, result.exitCode());
            assertEquals(bytes > 512 * 1024, result.truncated());
            assertEquals("x".repeat(Math.min(bytes, 512 * 1024)), result.output());
        }
    }

    @Test
    void largeStderrOutputCompletesWithExplicitTruncation() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(sandbox);

        ExecuteResponse result =
                filesystem.execute(
                        RuntimeContext.empty(), "head -c 2097152 /dev/zero | tr '\\000' x >&2", 10);

        assertTrue(result.isSuccess(), result.output());
        assertEquals(0, result.exitCode());
        assertTrue(result.truncated());
        assertTrue(result.output().startsWith("[stderr] "));
        assertEquals(512 * 1024 + "[stderr] ".length(), result.output().length());
    }

    @Test
    void unicodeCommandOutputRetainsItsByteLimitMarker() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(sandbox);

        ExecuteResponse result =
                filesystem.execute(
                        RuntimeContext.empty(),
                        "i=0; while [ \"$i\" -lt 20000 ]; do "
                                + "printf '资料资料资料资料资料资料资料资料资料资料\\n'; "
                                + "i=$((i+1)); done",
                        10);

        assertTrue(result.isSuccess(), result.output());
        assertEquals(0, result.exitCode());
        assertTrue(result.truncated(), "the limit is measured in bytes, not Unicode characters");
        assertTrue(result.output().length() < 512 * 1024);
        byte[] output = ("资料".repeat(10) + "\n").repeat(20000).getBytes(StandardCharsets.UTF_8);
        assertEquals(new String(output, 0, 512 * 1024, StandardCharsets.UTF_8), result.output());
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
    void filesystemCommandsPreserveQuotedUnicodePathsAndLiteralSearches() {
        SandboxBackedFilesystem fs = new SandboxBackedFilesystem();
        fs.setSandbox(sandbox);
        RuntimeContext rc = RuntimeContext.empty();
        String path = "/workspace/资料/a ' b.txt";
        String content = "first\nliteral .* second\nlast";

        assertTrue(fs.write(rc, path, content).isSuccess());
        assertTrue(fs.exists(rc, path));
        assertFalse(fs.write(rc, path, "overwrite").isSuccess());
        assertEquals(
                "literal .* second\nlast",
                fs.read(rc, path, 1, Integer.MAX_VALUE).fileData().content());
        assertFalse(fs.read(rc, path, Integer.MAX_VALUE, 1).isSuccess());
        assertEquals(
                List.of(path),
                fs.ls(rc, "/workspace/资料").entries().stream()
                        .map(io.agentscope.harness.agent.filesystem.model.FileInfo::path)
                        .toList());
        assertEquals(
                List.of(path),
                fs.glob(rc, "*.txt", "/workspace/资料").matches().stream()
                        .map(io.agentscope.harness.agent.filesystem.model.FileInfo::path)
                        .toList());
        assertTrue(fs.write(rc, "/workspace/资料/.hidden.txt", "hidden").isSuccess());
        assertEquals(2, fs.ls(rc, "/workspace/资料").entries().size());
        assertTrue(fs.write(rc, "/workspace/资料/excluded.md", "literal .* excluded").isSuccess());
        var matches = fs.grep(rc, ".*", "/workspace/资料", "*.txt");
        assertTrue(matches.isSuccess(), matches.error());
        assertEquals(1, matches.matches().size());
        assertEquals(path, matches.matches().get(0).path());
        assertTrue(fs.edit(rc, path, "second", "changed", false).isSuccess());
        assertFalse(fs.edit(rc, path, "absent", "changed", false).isSuccess());
        assertEquals(
                "first\nliteral .* changed\nlast", fs.read(rc, path, 0, 0).fileData().content());

        String moved = "/workspace/moved/资料.txt";
        assertTrue(fs.move(rc, path, moved).isSuccess());
        assertFalse(fs.exists(rc, path));
        assertTrue(fs.exists(rc, moved));
        assertTrue(fs.delete(rc, "/workspace/moved").isSuccess());
        assertFalse(fs.exists(rc, moved));
        assertTrue(fs.delete(rc, "/workspace/moved").isSuccess());
        assertFalse(fs.move(rc, moved, path).isSuccess());
    }

    @Test
    void filesystemTransfersKeepInputOrderAcrossEmptyBinaryAndFailedEntries() {
        SandboxBackedFilesystem fs = new SandboxBackedFilesystem();
        fs.setSandbox(sandbox);
        RuntimeContext rc = RuntimeContext.empty();
        byte[] binary = new byte[] {0, (byte) 0xff, 10, 127};
        var uploads =
                fs.uploadFiles(
                        rc,
                        List.of(
                                Map.entry("资料/empty.txt", new byte[0]),
                                Map.entry("../outside.bin", binary),
                                Map.entry("资料/blob.bin", binary),
                                new AbstractMap.SimpleImmutableEntry<>("资料/null.bin", null)));

        assertEquals(4, uploads.size());
        assertTrue(uploads.get(0).isSuccess());
        assertFalse(uploads.get(1).isSuccess());
        assertTrue(uploads.get(2).isSuccess());
        assertFalse(uploads.get(3).isSuccess());
        var downloads =
                fs.downloadFiles(rc, List.of("资料/blob.bin", "资料/missing.bin", "资料/empty.txt"));
        assertEquals(3, downloads.size());
        assertArrayEquals(binary, downloads.get(0).content());
        assertEquals("资料/missing.bin", downloads.get(1).path());
        assertFalse(downloads.get(1).isSuccess());
        assertArrayEquals(new byte[0], downloads.get(2).content());
        assertFalse(fs.exists(rc, "/outside.bin"));
    }

    @Test
    void filesystemSearchDistinguishesMissingRootsFromNoMatches() {
        SandboxBackedFilesystem fs = new SandboxBackedFilesystem();
        fs.setSandbox(sandbox);
        RuntimeContext rc = RuntimeContext.empty();
        assertFalse(fs.grep(rc, "needle", "/workspace/missing", null).isSuccess());
        assertFalse(fs.glob(rc, "*.txt", "/workspace/missing").isSuccess());
        assertTrue(fs.write(rc, "/workspace/a.txt", "other").isSuccess());
        var grep = fs.grep(rc, "needle", "/workspace", null);
        var glob = fs.glob(rc, "*.absent", "/workspace");
        assertTrue(grep.isSuccess(), grep.error());
        assertTrue(grep.matches().isEmpty());
        assertTrue(glob.isSuccess(), glob.error());
        assertTrue(glob.matches().isEmpty());
    }

    @Test
    void filesystemGlobSearchPreservesFindSyntaxAndSymlinkRoots() {
        SandboxBackedFilesystem fs = new SandboxBackedFilesystem();
        fs.setSandbox(sandbox);
        RuntimeContext rc = RuntimeContext.empty();
        String file = "/workspace/target/a ' b.txt";
        assertTrue(fs.write(rc, file, "{}\nx{}y\n;\n+").isSuccess());
        for (String pattern : List.of("{}", "x{}y", ";", "+")) {
            var result = fs.grep(rc, pattern, "/workspace/target", "*.txt");
            assertTrue(result.isSuccess(), pattern + ": " + result.error());
            assertTrue(result.matches().stream().anyMatch(match -> match.text().contains(pattern)));
            assertTrue(result.matches().stream().allMatch(match -> match.path().equals(file)));
        }
        assertTrue(
                fs.execute(rc, "ln -s target link && ln -s \"target/a ' b.txt\" link.txt", 10)
                        .isSuccess());
        for (String root : List.of("/workspace/link", "/workspace/link.txt")) {
            var result = fs.grep(rc, "x{}y", root, "*.txt");
            assertTrue(result.isSuccess(), result.error());
            assertEquals(1, result.matches().size(), root);
            assertEquals("x{}y", result.matches().get(0).text());
        }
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
