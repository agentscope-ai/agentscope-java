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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import io.agentscope.harness.agent.sandbox.SandboxState;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class PinnedSandboxFilesystemTest {

    @Test
    void releaseWaitsForStreamingUploadThenRejectsLaterUploads() throws Exception {
        String previous = System.getProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
        System.setProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY, "5000");
        BlockingSandbox sandbox = new StreamingSandbox();
        PinnedSandboxFilesystem.markSandboxAcquired(sandbox);
        PinnedSandboxFilesystem filesystem = new PinnedSandboxFilesystem(sandbox);
        InputStream source = mock(InputStream.class);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<FileUploadResponse> upload =
                    executor.submit(
                            () ->
                                    filesystem.uploadFile(
                                            RuntimeContext.empty(),
                                            "/workspace/session.jsonl",
                                            source,
                                            1));
            assertTrue(sandbox.uploadStarted.await(2, TimeUnit.SECONDS));
            Future<?> release =
                    executor.submit(() -> PinnedSandboxFilesystem.markSandboxReleased(sandbox));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!filesystem.isSandboxReleased() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(filesystem.isSandboxReleased());
            assertFalse(release.isDone(), "release must wait for the active streamed upload");

            sandbox.allowUploadToFinish.countDown();
            FileUploadResponse completed = upload.get(2, TimeUnit.SECONDS);
            assertTrue(completed.isSuccess());
            assertEquals("/workspace/session.jsonl", completed.path());
            release.get(2, TimeUnit.SECONDS);

            InputStream nextSource = mock(InputStream.class);
            FileUploadResponse rejected =
                    filesystem.uploadFile(
                            RuntimeContext.empty(), "/workspace/later.jsonl", nextSource, 1);
            assertFalse(rejected.isSuccess());
            assertEquals("/workspace/later.jsonl", rejected.path());
            assertEquals("Sandbox has been released", rejected.error());
            verifyNoInteractions(source, nextSource);
        } finally {
            sandbox.allowUploadToFinish.countDown();
            executor.shutdownNow();
            restoreTimeoutProperty(previous);
        }
    }

    @Test
    void releaseWaitsForActiveUploadThenRejectsLaterUploads() throws Exception {
        String previous = System.getProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
        System.setProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY, "5000");
        BlockingSandbox sandbox = new BlockingSandbox();
        PinnedSandboxFilesystem.markSandboxAcquired(sandbox);
        PinnedSandboxFilesystem filesystem = new PinnedSandboxFilesystem(sandbox);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> upload =
                    executor.submit(
                            () ->
                                    filesystem.uploadFiles(
                                            RuntimeContext.empty(),
                                            List.of(Map.entry("session.jsonl", new byte[] {1}))));
            assertTrue(sandbox.uploadStarted.await(2, TimeUnit.SECONDS));

            Future<?> release =
                    executor.submit(() -> PinnedSandboxFilesystem.markSandboxReleased(sandbox));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!filesystem.isSandboxReleased() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(filesystem.isSandboxReleased(), "release must be visible before draining");
            assertFalse(release.isDone(), "release should briefly coordinate with active upload");

            sandbox.allowUploadToFinish.countDown();
            upload.get(2, TimeUnit.SECONDS);
            release.get(2, TimeUnit.SECONDS);

            var rejected =
                    filesystem.uploadFiles(
                            RuntimeContext.empty(),
                            List.of(Map.entry("later.jsonl", new byte[] {2})));
            assertFalse(rejected.get(0).isSuccess());
        } finally {
            sandbox.allowUploadToFinish.countDown();
            executor.shutdownNow();
            restoreTimeoutProperty(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 50})
    void releaseDoesNotWaitIndefinitelyForStalledUpload(long timeoutMillis) throws Exception {
        String previous = System.getProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
        System.setProperty(
                PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY,
                Long.toString(timeoutMillis));
        BlockingSandbox sandbox = new BlockingSandbox();
        PinnedSandboxFilesystem.markSandboxAcquired(sandbox);
        PinnedSandboxFilesystem filesystem = new PinnedSandboxFilesystem(sandbox);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> upload =
                    executor.submit(
                            () ->
                                    filesystem.uploadFiles(
                                            RuntimeContext.empty(),
                                            List.of(Map.entry("session.jsonl", new byte[] {1}))));
            assertTrue(sandbox.uploadStarted.await(2, TimeUnit.SECONDS));

            // Check configuration directly; do not distinguish 50 ms from the 1000 ms default
            // using a narrow wall-clock band on shared CI runners.
            assertEquals(timeoutMillis, PinnedSandboxFilesystem.releaseGateTimeoutMillis());
            Future<?> release =
                    executor.submit(() -> PinnedSandboxFilesystem.markSandboxReleased(sandbox));
            release.get(5, TimeUnit.SECONDS);
            assertFalse(upload.isDone(), "the simulated remote upload should still be stalled");
            assertTrue(filesystem.isSandboxReleased());
            assertFalse(filesystem.isSandboxRunning());
            assertFalse(
                    filesystem
                            .uploadFiles(
                                    RuntimeContext.empty(),
                                    List.of(Map.entry("later.jsonl", new byte[] {2})))
                            .get(0)
                            .isSuccess());
        } finally {
            sandbox.allowUploadToFinish.countDown();
            executor.shutdownNow();
            restoreTimeoutProperty(previous);
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "invalid", "9223372036854775808", ""})
    void invalidTimeoutFallsBackWithoutPreventingRelease(String value) {
        String previous = System.getProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
        try {
            System.clearProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
            assertEquals(1000, PinnedSandboxFilesystem.releaseGateTimeoutMillis());
            System.setProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY, value);
            assertEquals(1000, PinnedSandboxFilesystem.releaseGateTimeoutMillis());
            BlockingSandbox sandbox = new BlockingSandbox();
            PinnedSandboxFilesystem filesystem = new PinnedSandboxFilesystem(sandbox);
            PinnedSandboxFilesystem.markSandboxReleased(sandbox);
            assertTrue(filesystem.isSandboxReleased());
        } finally {
            restoreTimeoutProperty(previous);
        }
    }

    private static void restoreTimeoutProperty(String previous) {
        if (previous == null) {
            System.clearProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY);
        } else {
            System.setProperty(PinnedSandboxFilesystem.RELEASE_GATE_TIMEOUT_PROPERTY, previous);
        }
    }

    @Test
    void reacquireCreatesNewGateGenerationForSameSandboxObject() {
        BlockingSandbox sandbox = new BlockingSandbox();
        PinnedSandboxFilesystem oldFilesystem = new PinnedSandboxFilesystem(sandbox);
        PinnedSandboxFilesystem.markSandboxReleased(sandbox);

        PinnedSandboxFilesystem.markSandboxAcquired(sandbox);
        PinnedSandboxFilesystem newFilesystem = new PinnedSandboxFilesystem(sandbox);

        assertFalse(oldFilesystem.isSandboxRunning());
        assertTrue(newFilesystem.isSandboxRunning());
    }

    @Test
    void distinctEqualSandboxObjectsUseIndependentGates() {
        EqualSandbox first = new EqualSandbox();
        EqualSandbox second = new EqualSandbox();
        PinnedSandboxFilesystem firstFilesystem = new PinnedSandboxFilesystem(first);
        PinnedSandboxFilesystem secondFilesystem = new PinnedSandboxFilesystem(second);

        PinnedSandboxFilesystem.markSandboxReleased(first);

        assertFalse(firstFilesystem.isSandboxRunning());
        assertTrue(secondFilesystem.isSandboxRunning());
    }

    private static class BlockingSandbox implements Sandbox {
        private final CountDownLatch uploadStarted = new CountDownLatch(1);
        private final CountDownLatch allowUploadToFinish = new CountDownLatch(1);

        @Override
        public void start() {}

        @Override
        public void stop() {}

        @Override
        public void close() {}

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public SandboxState getState() {
            return null;
        }

        @Override
        public ExecResult exec(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public InputStream persistWorkspace() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void hydrateWorkspace(InputStream archive) throws InterruptedException {
            uploadStarted.countDown();
            allowUploadToFinish.await();
        }
    }

    private static final class EqualSandbox extends BlockingSandbox {
        @Override
        public boolean equals(Object other) {
            return other instanceof EqualSandbox;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    private static final class StreamingSandbox extends BlockingSandbox
            implements SandboxFileTransfer {
        @Override
        public boolean supportsFileTransfer(String path) {
            return true;
        }

        @Override
        public void uploadFile(String path, byte[] content) {
            throw new AssertionError("The streaming API must not fall back to byte arrays");
        }

        @Override
        public void uploadFile(String path, InputStream content, long contentLength)
                throws InterruptedException {
            hydrateWorkspace(content);
        }

        @Override
        public byte[] downloadFile(String path) {
            throw new UnsupportedOperationException();
        }
    }
}
