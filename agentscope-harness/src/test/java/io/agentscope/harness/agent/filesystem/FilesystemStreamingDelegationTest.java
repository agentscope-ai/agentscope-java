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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FilesystemStreamingDelegationTest {

    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("s1").build();

    @Test
    void overlayUploadsOnlyToUpperAndReadsTheFirstExistingLayer() {
        AbstractFilesystem upper = mock(AbstractFilesystem.class);
        AbstractFilesystem lower = mock(AbstractFilesystem.class);
        OverlayFilesystem overlay = new OverlayFilesystem(upper, lower);
        InputStream source = mock(InputStream.class);
        OutputStream sink = mock(OutputStream.class);
        FileUploadResponse upload = FileUploadResponse.success("/shared.bin");
        FileDownloadResponse ownDownload = FileDownloadResponse.success("/own.bin");
        FileDownloadResponse sharedDownload = FileDownloadResponse.success("/shared.bin");
        when(upper.uploadFile(context, "/shared.bin", source, 4)).thenReturn(upload);
        when(upper.exists(context, "/own.bin")).thenReturn(true);
        when(upper.downloadFile(context, "/own.bin", sink)).thenReturn(ownDownload);
        when(lower.downloadFile(context, "/shared.bin", sink)).thenReturn(sharedDownload);

        assertSame(upload, overlay.uploadFile(context, "/shared.bin", source, 4));
        assertSame(ownDownload, overlay.downloadFile(context, "/own.bin", sink));
        assertSame(sharedDownload, overlay.downloadFile(context, "/shared.bin", sink));

        verify(upper).uploadFile(context, "/shared.bin", source, 4);
        verify(upper).exists(context, "/own.bin");
        verify(upper).downloadFile(context, "/own.bin", sink);
        verify(upper).exists(context, "/shared.bin");
        verify(lower).downloadFile(context, "/shared.bin", sink);
        verifyNoMoreInteractions(upper, lower);
        verifyNoInteractions(source, sink);
    }

    @Test
    void overlayPropagatesAnUpperReadFailureWithoutReadingLower() {
        AbstractFilesystem upper = mock(AbstractFilesystem.class);
        AbstractFilesystem lower = mock(AbstractFilesystem.class);
        OverlayFilesystem overlay = new OverlayFilesystem(upper, lower);
        OutputStream sink = mock(OutputStream.class);
        FileDownloadResponse failure = FileDownloadResponse.fail("/shared.bin", "read failed");
        when(upper.exists(context, "/shared.bin")).thenReturn(true);
        when(upper.downloadFile(context, "/shared.bin", sink)).thenReturn(failure);

        assertSame(failure, overlay.downloadFile(context, "/shared.bin", sink));

        verifyNoInteractions(lower, sink);
    }

    @Test
    void bakedContextReplacesTheCallerIdentityForStreamingTransfers() {
        AbstractFilesystem delegate = mock(AbstractFilesystem.class);
        RuntimeContext baked = RuntimeContext.builder().userId("bob").sessionId("s2").build();
        BakedContextFilesystem filesystem = new BakedContextFilesystem(delegate, baked);
        InputStream source = mock(InputStream.class);
        OutputStream sink = mock(OutputStream.class);
        FileUploadResponse upload = FileUploadResponse.fail("/note.bin", "permission_denied");
        FileDownloadResponse download = FileDownloadResponse.success("/note.bin");
        when(delegate.uploadFile(baked, "/note.bin", source, 4)).thenReturn(upload);
        when(delegate.downloadFile(baked, "/note.bin", sink)).thenReturn(download);

        assertSame(upload, filesystem.uploadFile(context, "/note.bin", source, 4));
        assertSame(download, filesystem.downloadFile(context, "/note.bin", sink));

        verify(delegate).uploadFile(baked, "/note.bin", source, 4);
        verify(delegate).downloadFile(baked, "/note.bin", sink);
        verifyNoMoreInteractions(delegate);
        verifyNoInteractions(source, sink);
    }

    @Test
    void routedSandboxPreservesTheSelectedStreamingBackend() {
        AbstractSandboxFilesystem primary = mock(AbstractSandboxFilesystem.class);
        AbstractFilesystem memories = mock(AbstractFilesystem.class);
        RoutedSandboxFilesystem filesystem =
                new RoutedSandboxFilesystem(primary, Map.of("memory/", memories));
        InputStream source = mock(InputStream.class);
        OutputStream sink = mock(OutputStream.class);
        when(memories.uploadFile(context, "/note.bin", source, 4))
                .thenReturn(FileUploadResponse.fail("/note.bin", "permission_denied"));
        when(memories.downloadFile(context, "/note.bin", sink))
                .thenReturn(FileDownloadResponse.success("/note.bin"));

        FileUploadResponse upload = filesystem.uploadFile(context, "memory/note.bin", source, 4);
        FileDownloadResponse download = filesystem.downloadFile(context, "/memory/note.bin", sink);

        assertEquals("memory/note.bin", upload.path());
        assertEquals("permission_denied", upload.error());
        assertEquals("/memory/note.bin", download.path());
        assertTrue(download.isSuccess());

        verify(memories).uploadFile(context, "/note.bin", source, 4);
        verify(memories).downloadFile(context, "/note.bin", sink);
        verifyNoMoreInteractions(memories);
        verifyNoInteractions(primary, source, sink);
    }
}
