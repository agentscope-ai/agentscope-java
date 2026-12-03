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
package io.agentscope.harness.agent.filesystem.local;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFilesystemStreamingTest {

    @TempDir Path workspace;

    @Test
    void streamingTransfers_preserveBinaryContentAndCallerStreams() throws Exception {
        LocalFilesystem filesystem = new LocalFilesystem(workspace);
        byte[] content = new byte[65_537];
        new Random(1).nextBytes(content);
        TrackingInput input = new TrackingInput(content);
        TrackingOutput output = new TrackingOutput();

        FileUploadResponse upload =
                filesystem.uploadFile(
                        RuntimeContext.empty(), "nested/data.bin", input, content.length);
        FileDownloadResponse download =
                filesystem.downloadFile(RuntimeContext.empty(), "nested/data.bin", output);

        assertTrue(upload.isSuccess());
        assertEquals("nested/data.bin", upload.path());
        assertTrue(download.isSuccess());
        assertEquals("nested/data.bin", download.path());
        assertNull(download.content());
        assertArrayEquals(content, Files.readAllBytes(workspace.resolve("nested/data.bin")));
        assertArrayEquals(content, output.toByteArray());
        assertFalse(input.closed);
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void streamingTransfers_respectExcludedSubtree() throws IOException {
        Path excluded = Files.createDirectory(workspace.resolve("excluded"));
        Files.writeString(excluded.resolve("file.txt"), "original");
        LocalFilesystem filesystem = new LocalFilesystem(workspace).excludeSubtree(excluded);
        String key = "excluded/file.txt";
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[] {1});
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        assertFalse(filesystem.uploadFile(RuntimeContext.empty(), key, input, 1).isSuccess());
        assertFalse(filesystem.downloadFile(RuntimeContext.empty(), key, sink).isSuccess());
        assertEquals(1, input.available());
        assertEquals(0, sink.size());
        assertEquals("original", Files.readString(excluded.resolve("file.txt")));
    }

    @Test
    void uploadFile_rejectsShortAndLongContentWithoutClosingInput() {
        LocalFilesystem filesystem = new LocalFilesystem(workspace);
        TrackingInput shortInput = new TrackingInput(new byte[] {1});
        TrackingInput longInput = new TrackingInput(new byte[] {1, 2, 3});

        FileUploadResponse shortResult =
                filesystem.uploadFile(RuntimeContext.empty(), "short.bin", shortInput, 2);
        FileUploadResponse longResult =
                filesystem.uploadFile(RuntimeContext.empty(), "long.bin", longInput, 2);

        assertFalse(shortResult.isSuccess());
        assertEquals("short.bin", shortResult.path());
        assertEquals("File content is shorter than the declared length", shortResult.error());
        assertFalse(longResult.isSuccess());
        assertEquals("long.bin", longResult.path());
        assertEquals("File content exceeds the declared length", longResult.error());
        assertFalse(shortInput.closed);
        assertFalse(longInput.closed);
    }

    @Test
    void streamingTransfers_checkPathPolicyBeforeConsumingCallerData(@TempDir Path outside)
            throws Exception {
        Path privateFile = outside.resolve("private.bin");
        Files.write(privateFile, new byte[] {7});
        LocalFilesystem filesystem =
                new LocalFilesystem(workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);
        TrackingInput input = new TrackingInput(new byte[] {1, 2});
        TrackingOutput output = new TrackingOutput();

        FileUploadResponse upload =
                filesystem.uploadFile(RuntimeContext.empty(), privateFile.toString(), input, 2);
        FileDownloadResponse download =
                filesystem.downloadFile(RuntimeContext.empty(), privateFile.toString(), output);

        assertEquals(privateFile.toString(), upload.path());
        assertEquals("permission_denied", upload.error());
        assertEquals(privateFile.toString(), download.path());
        assertEquals("permission_denied", download.error());
        assertEquals(2, input.available());
        assertEquals(0, output.size());
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(privateFile));
    }

    @Test
    void streamingTransfers_preserveRuntimeNamespaceAndBlockSiblingAccess() throws Exception {
        LocalFilesystem filesystem =
                new LocalFilesystem(
                                workspace,
                                LocalFsMode.ROOTED,
                                PathPolicy.empty(),
                                10,
                                context -> List.of(context.getUserId()))
                        .namespaceBoundary(true);
        RuntimeContext alice = RuntimeContext.builder().userId("alice").build();
        RuntimeContext bob = RuntimeContext.builder().userId("bob").build();
        assertTrue(
                filesystem
                        .uploadFile(alice, "file.bin", new ByteArrayInputStream(new byte[] {1}), 1)
                        .isSuccess());
        assertTrue(
                filesystem
                        .uploadFile(bob, "file.bin", new ByteArrayInputStream(new byte[] {2}), 1)
                        .isSuccess());
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        assertTrue(filesystem.downloadFile(alice, "file.bin", output).isSuccess());

        assertArrayEquals(new byte[] {1}, output.toByteArray());
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(workspace.resolve("bob/file.bin")));
        FileDownloadResponse denied =
                filesystem.downloadFile(
                        alice,
                        workspace.resolve("bob/file.bin").toString(),
                        new ByteArrayOutputStream());
        assertEquals("permission_denied", denied.error());
    }

    @Test
    void streamingTransfers_reportCallerStreamFailures() throws Exception {
        LocalFilesystem filesystem = new LocalFilesystem(workspace);
        IOException inputFailure = new IOException("source failed");
        InputStream failingInput =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw inputFailure;
                    }
                };
        FileUploadResponse upload =
                filesystem.uploadFile(RuntimeContext.empty(), "input.bin", failingInput, 1);
        assertEquals("input.bin", upload.path());
        assertEquals(inputFailure.getMessage(), upload.error());
        Files.write(workspace.resolve("output.bin"), new byte[] {1});
        IOException outputFailure = new IOException("destination failed");
        OutputStream failingOutput =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw outputFailure;
                    }
                };
        FileDownloadResponse download =
                filesystem.downloadFile(RuntimeContext.empty(), "output.bin", failingOutput);
        assertEquals("output.bin", download.path());
        assertEquals(outputFailure.getMessage(), download.error());
    }

    @Test
    void streamingTransfers_reportFileErrorsAndKeepInvalidArgumentsAsExceptions() {
        LocalFilesystem filesystem = new LocalFilesystem(workspace);
        assertEquals(
                "file_not_found",
                filesystem
                        .downloadFile(
                                RuntimeContext.empty(), "missing.bin", new ByteArrayOutputStream())
                        .error());
        assertEquals(
                "is_directory",
                filesystem
                        .downloadFile(RuntimeContext.empty(), "/", new ByteArrayOutputStream())
                        .error());
        assertThrows(
                NullPointerException.class,
                () -> filesystem.uploadFile(RuntimeContext.empty(), "file.bin", null, 0));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        filesystem.uploadFile(
                                RuntimeContext.empty(),
                                "file.bin",
                                InputStream.nullInputStream(),
                                -1));
        assertThrows(
                NullPointerException.class,
                () -> filesystem.downloadFile(RuntimeContext.empty(), "file.bin", null));
    }

    @Test
    void streamingTransfers_reportIoFailuresWithoutMessages() throws Exception {
        LocalFilesystem filesystem = new LocalFilesystem(workspace);
        InputStream input =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException();
                    }
                };
        FileUploadResponse upload =
                filesystem.uploadFile(RuntimeContext.empty(), "input.bin", input, 1);
        assertFalse(upload.isSuccess());
        assertEquals("java.io.IOException", upload.error());
        Files.write(workspace.resolve("output.bin"), new byte[] {1});
        OutputStream output =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw new IOException();
                    }
                };
        FileDownloadResponse download =
                filesystem.downloadFile(RuntimeContext.empty(), "output.bin", output);
        assertFalse(download.isSuccess());
        assertEquals("java.io.IOException", download.error());
    }

    private static final class TrackingInput extends ByteArrayInputStream {
        private boolean closed;

        private TrackingInput(byte[] content) {
            super(content);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TrackingOutput extends ByteArrayOutputStream {
        private boolean closed;
        private boolean flushed;

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void flush() {
            flushed = true;
        }
    }
}
