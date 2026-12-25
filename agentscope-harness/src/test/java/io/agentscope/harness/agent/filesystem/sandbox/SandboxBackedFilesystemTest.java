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
package io.agentscope.harness.agent.filesystem.sandbox;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SandboxBackedFilesystemTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false"})
    void transferEditsShareTheSandboxAcrossBindingsAndProxies(
            boolean separateProxy, boolean useFallbackBinding, @TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("file"), "one two");
        Path other = Files.writeString(dir.resolve("other"), "three");
        CountDownLatch firstRead = new CountDownLatch(1);
        CountDownLatch allowUpload = new CountDownLatch(1);
        class TransferSandbox extends BaseFakeSandbox implements SandboxFileTransfer {
            TransferSandbox() {
                super(new ExecResult(127, "", "python3: not found", false));
            }

            @Override
            public boolean supportsFileTransfer(String path) {
                return path.startsWith("/workspace/");
            }

            @Override
            public byte[] downloadFile(String path) throws Exception {
                byte[] snapshot = Files.readAllBytes(dir.resolve(Path.of(path).getFileName()));
                if (path.equals("/workspace/file") && firstRead.getCount() != 0) {
                    firstRead.countDown();
                    assertTrue(allowUpload.await(10, TimeUnit.SECONDS));
                }
                return snapshot;
            }

            @Override
            public void uploadFile(String path, byte[] content) throws Exception {
                Files.write(dir.resolve(Path.of(path).getFileName()), content);
            }
        }
        var sandbox = new TransferSandbox();
        var fs = new SandboxBackedFilesystem();
        fs.setSandbox(sandbox);
        var peer = separateProxy ? new SandboxBackedFilesystem() : fs;
        var bound =
                RuntimeContext.builder()
                        .put(SandboxAcquireResult.class, SandboxAcquireResult.userManaged(sandbox))
                        .build();
        var firstContext = useFallbackBinding ? RT : bound;
        var nextSandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        var pool = Executors.newFixedThreadPool(3);
        try {
            var first =
                    pool.submit(() -> fs.edit(firstContext, "/workspace/file", "one", "1", false));
            assertTrue(firstRead.await(5, TimeUnit.SECONDS));
            var second = pool.submit(() -> peer.edit(bound, "/workspace/file", "two", "2", false));
            var independent =
                    pool.submit(() -> fs.edit(bound, "/workspace/other", "three", "3", false));
            assertTrue(independent.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals("3", Files.readString(other));
            assertThrows(TimeoutException.class, () -> second.get(200, TimeUnit.MILLISECONDS));
            // A concurrent call can rebind the proxy while the first edit is in flight.
            fs.setSandbox(nextSandbox);
            allowUpload.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, nextSandbox.hydrateCalls);
            assertTrue(second.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals("1 2", Files.readString(file));
        } finally {
            allowUpload.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void releasedContextCannotFallBackToAnotherCallsSandbox() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox previous = new FakeSandbox(new ExecResult(0, "", "", false));
        FakeSandbox current = new FakeSandbox(new ExecResult(0, "", "", false));
        SandboxAcquireResult acquired = SandboxAcquireResult.userManaged(previous);
        RuntimeContext stale =
                RuntimeContext.builder().put(SandboxAcquireResult.class, acquired).build();
        acquired.beginRelease();
        filesystem.setSandbox(current);

        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> filesystem.execute(stale, "echo stale", 1));
        assertNull(previous.lastCommand);
        assertNull(current.lastCommand);
    }

    @Test
    void executePreservesConfirmedTimeoutAndPartialOutput() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        BaseFakeSandbox sandbox =
                new BaseFakeSandbox(new ExecResult(0, "", "", false)) {
                    @Override
                    public ExecResult exec(
                            RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
                        throw new SandboxException.ExecException(
                                124, "partial output", "Command timed out", true);
                    }
                };
        filesystem.setSandbox(sandbox);

        var result = filesystem.execute(RT, "sleep 60", 60);

        assertEquals(124, result.exitCode());
        assertTrue(result.timedOut());
        assertTrue(result.output().contains("partial output"));
    }

    @Test
    void executePreservesTruncationWhenCommandFails() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        BaseFakeSandbox sandbox =
                new BaseFakeSandbox(new ExecResult(0, "", "", false)) {
                    @Override
                    public ExecResult exec(
                            RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
                        throw new SandboxException.ExecException(
                                new ExecResult(7, "partial output", "", true));
                    }
                };
        filesystem.setSandbox(sandbox);

        var result = filesystem.execute(RT, "large command", 30);

        assertEquals(7, result.exitCode());
        assertTrue(result.truncated());
        assertTrue(result.output().contains("partial output"));
    }

    @Test
    void downloadFiles_decodesWrappedBase64Output() {
        byte[] expected = new byte[] {1, 2, 3, 4, 5, 6};
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "AQID\nBAUG", "", false));
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/tmp/data.bin"));

        assertEquals("base64 '/tmp/data.bin'", sandbox.lastCommand);
        assertEquals(1, responses.size());
        assertTrue(responses.get(0).isSuccess());
        assertEquals("/tmp/data.bin", responses.get(0).path());
        assertArrayEquals(expected, responses.get(0).content());
    }

    @Test
    void downloadFiles_decodesEmptyPayloadWhenStdoutIsNull() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, null, "", false));
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/tmp/empty.bin"));

        assertEquals("base64 '/tmp/empty.bin'", sandbox.lastCommand);
        assertEquals(1, responses.size());
        assertTrue(responses.get(0).isSuccess());
        assertEquals("/tmp/empty.bin", responses.get(0).path());
        assertArrayEquals(new byte[0], responses.get(0).content());
    }

    @Test
    void downloadFiles_returnsFailureWhenCommandFails() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(1, "", "boom", false));
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/tmp/fail.bin"));

        assertEquals("base64 '/tmp/fail.bin'", sandbox.lastCommand);
        assertEquals(1, responses.size());
        assertTrue(!responses.get(0).isSuccess());
        assertEquals("/tmp/fail.bin", responses.get(0).path());
        assertEquals("[stderr] boom", responses.get(0).error());
    }

    @Test
    void downloadFiles_rejectsTruncatedExecOutput() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "partial", "", true));
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/tmp/truncated.bin"));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("File download output was truncated by the sandbox", responses.get(0).error());
    }

    @Test
    void downloadFiles_rejectsTruncatedFailedExecOutput() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        BaseFakeSandbox sandbox =
                new BaseFakeSandbox(new ExecResult(0, "", "", false)) {
                    @Override
                    public ExecResult exec(
                            RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
                        throw new SandboxException.ExecException(
                                new ExecResult(7, "partial", "", true));
                    }
                };
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/tmp/truncated.bin"));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("File download output was truncated by the sandbox", responses.get(0).error());
    }

    @Test
    void uploadFiles_prefersNativeTransferWhenSupported() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(
                        RT, List.of(Map.entry("/workspace/a.txt", new byte[] {7, 8})));

        assertTrue(responses.get(0).isSuccess());
        assertArrayEquals(new byte[] {7, 8}, sandbox.uploaded.get("/workspace/a.txt"));
        assertEquals(null, sandbox.lastCommand);
    }

    @Test
    void uploadFiles_resolvesRelativePathForNativeTransfer() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(
                        RT,
                        List.of(
                                Map.entry(
                                        "agents/通用智能助手/sessions/sessions.json",
                                        new byte[] {3, 1, 4})));

        assertTrue(responses.get(0).isSuccess());
        assertArrayEquals(
                new byte[] {3, 1, 4},
                sandbox.uploaded.get("/workspace/agents/通用智能助手/sessions/sessions.json"));
        assertNull(sandbox.lastCommand);
        assertEquals(0, sandbox.hydrateCalls);
    }

    @Test
    void uploadFiles_rejectsNullContentOnNativeTransferPath() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(
                        RT, List.of(new AbstractMap.SimpleImmutableEntry<>("agents/a.txt", null)));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("File content must not be null", responses.get(0).error());
        assertTrue(sandbox.uploaded.isEmpty());
        assertEquals(0, sandbox.hydrateCalls);
    }

    @Test
    void uploadFiles_fallsBackToHydrationWhenRootUnavailable() throws Exception {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        sandbox.state.setWorkspaceSpec(null);
        filesystem.setSandbox(sandbox);
        byte[] content = new byte[] {5};

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(RT, List.of(Map.entry("agents/a.jsonl", content)));

        assertTrue(responses.get(0).isSuccess());
        assertTrue(sandbox.uploaded.isEmpty());
        assertEquals(1, sandbox.hydrateCalls);
        assertArchive(sandbox.hydratedArchive, "agents/a.jsonl", content);
    }

    @Test
    void uploadFiles_usesTarHydrationForUnsupportedNativePaths() throws Exception {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        // File API rooted outside the workspace: resolved paths stay unsupported natively.
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/data");
        filesystem.setSandbox(sandbox);
        byte[] content = "session-data".getBytes(StandardCharsets.UTF_8);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(RT, List.of(Map.entry("./agents/session.jsonl", content)));

        assertTrue(responses.get(0).isSuccess());
        assertTrue(sandbox.uploaded.isEmpty());
        assertNull(sandbox.lastCommand);
        assertEquals(1, sandbox.hydrateCalls);
        assertArchive(sandbox.hydratedArchive, "agents/session.jsonl", content);
    }

    @Test
    void uploadFiles_streamsLargeAbsoluteWorkspaceFileWithoutExec() throws Exception {
        byte[] content = new byte[256 * 1024];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 251);
        }
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        sandbox.workspaceSpec.setRoot("\\workspace\\\\");
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(
                        RT,
                        List.of(Map.entry("\\workspace\\agents\\large-session.jsonl", content)));

        assertTrue(responses.get(0).isSuccess());
        assertNull(sandbox.lastCommand);
        assertEquals(1, sandbox.hydrateCalls);
        assertArchive(sandbox.hydratedArchive, "agents/large-session.jsonl", content);
    }

    @Test
    void uploadFiles_reportsHydrationFailure() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        sandbox.failHydration = true;
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(RT, List.of(Map.entry("agents/a.jsonl", new byte[] {1})));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("hydrate down", responses.get(0).error());
    }

    @Test
    void uploadFiles_rejectsNullContentAndUnsafePaths() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        filesystem.setSandbox(sandbox);

        List<Map.Entry<String, byte[]>> files =
                List.of(
                        new AbstractMap.SimpleImmutableEntry<>("agents/null.jsonl", null),
                        Map.entry("../outside.jsonl", new byte[] {1}),
                        Map.entry("/etc/outside.jsonl", new byte[] {2}),
                        Map.entry("/workspace", new byte[] {3}),
                        Map.entry("./", new byte[] {4}));
        List<FileUploadResponse> responses = filesystem.uploadFiles(RT, files);

        assertEquals(5, responses.size());
        assertTrue(responses.stream().noneMatch(FileUploadResponse::isSuccess));
        assertEquals(0, sandbox.hydrateCalls);
    }

    @Test
    void uploadFiles_requiresWorkspaceStateForAbsolutePath() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        sandbox.state = null;
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(RT, List.of(Map.entry("/workspace/a.txt", new byte[] {1})));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("Sandbox workspace root is unavailable", responses.get(0).error());
    }

    @Test
    void uploadFiles_rejectsMissingBlankAndRelativeWorkspaceRoots() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        filesystem.setSandbox(sandbox);

        sandbox.state.setWorkspaceSpec(null);
        FileUploadResponse missingSpec =
                filesystem
                        .uploadFiles(RT, List.of(Map.entry("/workspace/a.txt", new byte[] {1})))
                        .get(0);
        sandbox.state.setWorkspaceSpec(sandbox.workspaceSpec);
        sandbox.workspaceSpec.setRoot(" ");
        FileUploadResponse blankRoot =
                filesystem
                        .uploadFiles(RT, List.of(Map.entry("/workspace/b.txt", new byte[] {2})))
                        .get(0);
        sandbox.workspaceSpec.setRoot("workspace");
        FileUploadResponse relativeRoot =
                filesystem
                        .uploadFiles(RT, List.of(Map.entry("/workspace/c.txt", new byte[] {3})))
                        .get(0);

        assertEquals("Sandbox workspace root is unavailable", missingSpec.error());
        assertEquals("Sandbox workspace root is unavailable", blankRoot.error());
        assertEquals("Sandbox workspace root must be absolute: workspace", relativeRoot.error());
        assertEquals(0, sandbox.hydrateCalls);
    }

    @Test
    void uploadFiles_acceptsRootWorkspaceAndDotPrefix() throws Exception {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeSandbox sandbox = new FakeSandbox(new ExecResult(0, "", "", false));
        sandbox.workspaceSpec.setRoot("/");
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(
                        RT, List.of(Map.entry("/agents/root.jsonl", new byte[] {4, 5})));

        assertTrue(responses.get(0).isSuccess());
        assertArchive(sandbox.hydratedArchive, "agents/root.jsonl", new byte[] {4, 5});
    }

    @Test
    void downloadFiles_prefersNativeTransferWhenSupported() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        sandbox.uploaded.put("/workspace/b.bin", new byte[] {9, 9});
        filesystem.setSandbox(sandbox);

        List<FileDownloadResponse> responses =
                filesystem.downloadFiles(RT, List.of("/workspace/b.bin"));

        assertTrue(responses.get(0).isSuccess());
        assertArrayEquals(new byte[] {9, 9}, responses.get(0).content());
        assertEquals(null, sandbox.lastCommand);
    }

    @Test
    void uploadFiles_reportsNativeTransferFailure() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        sandbox.failTransfers = true;
        filesystem.setSandbox(sandbox);

        List<FileUploadResponse> responses =
                filesystem.uploadFiles(RT, List.of(Map.entry("/workspace/c.txt", new byte[] {1})));

        assertTrue(!responses.get(0).isSuccess());
        assertEquals("transfer down", responses.get(0).error());
    }

    @Test
    void streamingTransfers_useThePerCallSandbox() throws Exception {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox fallback = new FakeTransferSandbox("/workspace");
        FakeTransferSandbox selected = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(fallback);
        RuntimeContext context =
                RuntimeContext.builder()
                        .put(SandboxAcquireResult.class, SandboxAcquireResult.userManaged(selected))
                        .build();
        byte[] content = new byte[] {1, 2, 3};
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        FileUploadResponse upload =
                filesystem.uploadFile(context, "./结果.bin", new ByteArrayInputStream(content), 3);
        FileDownloadResponse download = filesystem.downloadFile(context, "./结果.bin", output);

        assertTrue(upload.isSuccess());
        assertTrue(download.isSuccess());
        assertEquals("./结果.bin", upload.path());
        assertEquals("./结果.bin", download.path());
        assertNull(download.content());
        assertArrayEquals(content, output.toByteArray());
        assertEquals(1, selected.streamUploads);
        assertEquals(1, selected.streamDownloads);
        assertTrue(fallback.uploaded.isEmpty());
        assertNull(selected.lastCommand);
        assertEquals(0, selected.hydrateCalls);
    }

    @Test
    void streamingTransfers_doNotRetryFailedNativeTransfers() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        sandbox.failTransfers = true;
        filesystem.setSandbox(sandbox);

        FileUploadResponse upload =
                filesystem.uploadFile(RT, "data.bin", new ByteArrayInputStream(new byte[] {1}), 1);
        FileDownloadResponse download =
                filesystem.downloadFile(RT, "/workspace/data.bin", new ByteArrayOutputStream());

        assertTrue(!upload.isSuccess());
        assertTrue(!download.isSuccess());
        assertEquals("transfer down", upload.error());
        assertEquals("transfer down", download.error());

        assertEquals(1, sandbox.streamUploads);
        assertEquals(1, sandbox.streamDownloads);
        assertEquals(0, sandbox.hydrateCalls);
        assertNull(sandbox.lastCommand);
    }

    @Test
    void streamingTransfers_resolveRelativePathsAtFilesystemRoot() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/");
        sandbox.workspaceSpec.setRoot("/");
        filesystem.setSandbox(sandbox);
        byte[] content = new byte[] {4, 5};
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        FileUploadResponse upload =
                filesystem.uploadFile(
                        RT, "data.bin", new ByteArrayInputStream(content), content.length);
        FileDownloadResponse download = filesystem.downloadFile(RT, "data.bin", output);

        assertTrue(upload.isSuccess());
        assertTrue(download.isSuccess());
        assertArrayEquals(content, sandbox.uploaded.get("/data.bin"));
        assertArrayEquals(content, output.toByteArray());
        assertEquals(1, sandbox.streamUploads);
        assertEquals(1, sandbox.streamDownloads);
        assertEquals(0, sandbox.hydrateCalls);
        assertNull(sandbox.lastCommand);
    }

    @Test
    void uploadFile_keepsArchiveFallbackForUnsupportedNativePaths() throws Exception {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/other");
        filesystem.setSandbox(sandbox);
        byte[] content = new byte[] {4, 5};

        FileUploadResponse result =
                filesystem.uploadFile(
                        RT, "data.bin", new ByteArrayInputStream(content), content.length);

        assertTrue(result.isSuccess());
        assertEquals(0, sandbox.streamUploads);
        assertEquals(1, sandbox.hydrateCalls);
        assertArchive(sandbox.hydratedArchive, "data.bin", content);
    }

    @Test
    void downloadFile_keepsExecFallbackForUnsupportedNativePaths() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/other");
        filesystem.setSandbox(sandbox);
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        FileDownloadResponse result = filesystem.downloadFile(RT, "data.bin", output);

        assertTrue(result.isSuccess());
        assertEquals("data.bin", result.path());
        assertNull(result.content());
        assertEquals(0, output.size());
        assertEquals(0, sandbox.streamDownloads);
        assertEquals("base64 'data.bin'", sandbox.lastCommand);
    }

    @Test
    void uploadFile_reportsInputFailureWithoutRetry() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(sandbox);
        IOException failure = new IOException("input failed");
        InputStream input =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                };

        FileUploadResponse result = filesystem.uploadFile(RT, "data.bin", input, 1);

        assertTrue(!result.isSuccess());
        assertEquals("input failed", result.error());
        assertEquals(1, sandbox.streamUploads);
        assertEquals(0, sandbox.hydrateCalls);
    }

    @Test
    void streamingTransfers_reportFailuresWithoutMessages() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        filesystem.setSandbox(sandbox);
        InputStream input =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException();
                    }
                };
        OutputStream output =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw new IOException();
                    }
                };

        FileUploadResponse upload = filesystem.uploadFile(RT, "data.bin", input, 1);
        assertTrue(
                filesystem
                        .uploadFile(RT, "data.bin", new ByteArrayInputStream(new byte[] {1}), 1)
                        .isSuccess());
        FileDownloadResponse download = filesystem.downloadFile(RT, "/workspace/data.bin", output);

        assertTrue(!upload.isSuccess());
        assertTrue(!download.isSuccess());
        assertNotNull(upload.error());
        assertNotNull(download.error());
        assertEquals(0, sandbox.hydrateCalls);
        assertNull(sandbox.lastCommand);
    }

    @Test
    void streamingTransfers_preserveInterruptFlagWhenReportingFailure() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        FakeTransferSandbox sandbox = new FakeTransferSandbox("/workspace");
        sandbox.interruptTransfers = true;
        filesystem.setSandbox(sandbox);
        try {
            FileUploadResponse upload =
                    filesystem.uploadFile(
                            RT, "data.bin", new ByteArrayInputStream(new byte[] {1}), 1);
            assertTrue(!upload.isSuccess());
            assertTrue(Thread.currentThread().isInterrupted());
            Thread.interrupted();

            FileDownloadResponse download =
                    filesystem.downloadFile(RT, "/workspace/data.bin", new ByteArrayOutputStream());
            assertTrue(!download.isSuccess());
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, sandbox.hydrateCalls);
            assertNull(sandbox.lastCommand);
        } finally {
            Thread.interrupted();
        }
    }

    private static void assertArchive(byte[] archive, String expectedPath, byte[] expectedContent)
            throws IOException {
        try (TarArchiveInputStream tar =
                new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry entry = tar.getNextTarEntry();
            assertEquals(expectedPath, entry.getName());
            assertArrayEquals(expectedContent, tar.readAllBytes());
            assertNull(tar.getNextTarEntry());
        }
    }

    private static final class FakeTransferSandbox extends BaseFakeSandbox
            implements SandboxFileTransfer {

        private final String rootPrefix;
        private final Map<String, byte[]> uploaded = new HashMap<>();
        private boolean failTransfers;
        private boolean interruptTransfers;
        private int streamUploads;
        private int streamDownloads;

        private FakeTransferSandbox(String root) {
            super(new ExecResult(0, "", "", false));
            this.rootPrefix = "/".equals(root) ? root : root + "/";
        }

        @Override
        public boolean supportsFileTransfer(String absolutePath) {
            return absolutePath.startsWith(rootPrefix);
        }

        @Override
        public void uploadFile(String absolutePath, byte[] content) throws Exception {
            if (failTransfers) {
                throw new IllegalStateException("transfer down");
            }
            uploaded.put(absolutePath, content);
        }

        @Override
        public byte[] downloadFile(String absolutePath) throws Exception {
            if (failTransfers) {
                throw new IllegalStateException("transfer down");
            }
            return uploaded.get(absolutePath);
        }

        @Override
        public void uploadFile(String absolutePath, InputStream content, long contentLength)
                throws Exception {
            streamUploads++;
            if (interruptTransfers) {
                throw new InterruptedException("upload interrupted");
            }
            if (failTransfers) {
                throw new IllegalStateException("transfer down");
            }
            uploaded.put(absolutePath, FilesystemUtils.readUpload(content, contentLength));
        }

        @Override
        public void downloadFile(String absolutePath, OutputStream sink) throws Exception {
            streamDownloads++;
            if (interruptTransfers) {
                throw new InterruptedException("download interrupted");
            }
            if (failTransfers) {
                throw new IllegalStateException("transfer down");
            }
            sink.write(uploaded.get(absolutePath));
        }
    }

    private static final class FakeSandbox extends BaseFakeSandbox {

        private FakeSandbox(ExecResult execResult) {
            super(execResult);
        }
    }

    private static class BaseFakeSandbox implements Sandbox {

        private final ExecResult execResult;
        protected String lastCommand;
        protected WorkspaceSpec workspaceSpec = new WorkspaceSpec();
        protected SandboxState state;
        protected byte[] hydratedArchive;
        protected int hydrateCalls;
        protected boolean failHydration;

        protected BaseFakeSandbox(ExecResult execResult) {
            this.execResult = execResult;
            this.state = new TestSandboxState();
            this.state.setWorkspaceSpec(workspaceSpec);
        }

        @Override
        public void start() {}

        @Override
        public void stop() {}

        @Override
        public void shutdown() {}

        @Override
        public void close() {}

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public SandboxState getState() {
            return state;
        }

        @Override
        public ExecResult exec(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            this.lastCommand = command;
            return execResult;
        }

        @Override
        public InputStream persistWorkspace() {
            return InputStream.nullInputStream();
        }

        @Override
        public void hydrateWorkspace(InputStream archive) throws Exception {
            if (failHydration) {
                throw new IOException("hydrate down");
            }
            hydrateCalls++;
            hydratedArchive = archive.readAllBytes();
        }
    }

    private static final class TestSandboxState extends SandboxState {}
}
