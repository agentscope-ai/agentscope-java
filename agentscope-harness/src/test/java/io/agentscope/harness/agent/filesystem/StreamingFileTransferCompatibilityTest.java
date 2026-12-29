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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class StreamingFileTransferCompatibilityTest {

    private static final RuntimeContext RT = RuntimeContext.empty();
    private static final String PATH = "/data.bin";

    @Test
    void filesystemDefaults_delegateToLegacyBatchApi() throws Exception {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);
        byte[] content = new byte[] {0, 1, -1, 10};
        doReturn(List.of(FileUploadResponse.success(PATH)))
                .when(filesystem)
                .uploadFiles(same(RT), anyList());
        doReturn(List.of(FileDownloadResponse.success(PATH, content)))
                .when(filesystem)
                .downloadFiles(RT, List.of(PATH));
        TrackingInput input = new TrackingInput(content);
        TrackingOutput output = new TrackingOutput();

        FileUploadResponse upload = filesystem.uploadFile(RT, PATH, input, content.length);
        FileDownloadResponse download = filesystem.downloadFile(RT, PATH, output);

        verify(filesystem)
                .uploadFiles(
                        same(RT),
                        argThat(
                                files ->
                                        files.size() == 1
                                                && PATH.equals(files.get(0).getKey())
                                                && Arrays.equals(
                                                        content, files.get(0).getValue())));
        assertArrayEquals(content, output.toByteArray());
        assertTrue(upload.isSuccess());
        assertTrue(download.isSuccess());
        assertEquals(PATH, upload.path());
        assertEquals(PATH, download.path());
        assertNull(download.content());
        assertArrayEquals(content, filesystem.downloadFiles(RT, List.of(PATH)).get(0).content());
        assertFalse(input.closed);
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void filesystemDefaults_reportLegacyBackendErrors() {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);
        doReturn(List.of(FileUploadResponse.fail(PATH, "upload failed")))
                .when(filesystem)
                .uploadFiles(same(RT), anyList());
        doReturn(List.of(FileDownloadResponse.fail(PATH, "download failed")))
                .when(filesystem)
                .downloadFiles(RT, List.of(PATH));

        FileUploadResponse upload =
                filesystem.uploadFile(RT, PATH, new ByteArrayInputStream(new byte[0]), 0);
        FileDownloadResponse download =
                filesystem.downloadFile(RT, PATH, new ByteArrayOutputStream());

        assertFalse(upload.isSuccess());
        assertFalse(download.isSuccess());
        assertEquals("upload failed", upload.error());
        assertEquals("download failed", download.error());
    }

    @Test
    void uploadFile_rejectsLengthMismatchBeforeCallingLegacyBackend() {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);
        TrackingInput shortInput = new TrackingInput(new byte[] {1});
        TrackingInput longInput = new TrackingInput(new byte[] {1, 2, 3});

        assertFalse(filesystem.uploadFile(RT, PATH, shortInput, 2).isSuccess());
        assertFalse(filesystem.uploadFile(RT, PATH, longInput, 2).isSuccess());

        verify(filesystem, never()).uploadFiles(any(), anyList());
        assertFalse(shortInput.closed);
        assertFalse(longInput.closed);
    }

    @Test
    void downloadFile_reportsCallerOutputFailure() {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);
        doReturn(List.of(FileDownloadResponse.success(PATH, new byte[] {1})))
                .when(filesystem)
                .downloadFiles(RT, List.of(PATH));
        IOException failure = new IOException("output failed");
        OutputStream output =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw failure;
                    }
                };

        FileDownloadResponse result = filesystem.downloadFile(RT, PATH, output);

        assertFalse(result.isSuccess());
        assertEquals("output failed", result.error());
    }

    @Test
    void filesystemDefaults_reportStreamFailuresWithoutMessages() {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);
        doReturn(List.of(FileDownloadResponse.success(PATH, new byte[] {1})))
                .when(filesystem)
                .downloadFiles(RT, List.of(PATH));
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

        FileUploadResponse upload = filesystem.uploadFile(RT, PATH, input, 1);
        FileDownloadResponse download = filesystem.downloadFile(RT, PATH, output);

        assertFalse(upload.isSuccess());
        assertFalse(download.isSuccess());
        assertNotNull(upload.error());
        assertNotNull(download.error());
        verify(filesystem, never()).uploadFiles(any(), anyList());
    }

    @Test
    void uploadFile_rejectsInvalidArgumentsBeforeCallingLegacyBackend() {
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class, CALLS_REAL_METHODS);

        assertThrows(NullPointerException.class, () -> filesystem.uploadFile(RT, PATH, null, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> filesystem.uploadFile(RT, PATH, new ByteArrayInputStream(new byte[0]), -1));

        verify(filesystem, never()).uploadFiles(any(), anyList());
    }

    @Test
    void sandboxDefaults_delegateToLegacyFileTransferApi() throws Exception {
        SandboxFileTransfer transfer = mock(SandboxFileTransfer.class, CALLS_REAL_METHODS);
        byte[] content = new byte[] {1, 2, 3};
        doReturn(content).when(transfer).downloadFile(PATH);
        TrackingInput input = new TrackingInput(content);
        TrackingOutput output = new TrackingOutput();

        transfer.uploadFile(PATH, input, content.length);
        transfer.downloadFile(PATH, output);

        verify(transfer).uploadFile(PATH, content);
        assertArrayEquals(content, output.toByteArray());
        assertFalse(input.closed);
        assertFalse(output.closed);
        assertFalse(output.flushed);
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
