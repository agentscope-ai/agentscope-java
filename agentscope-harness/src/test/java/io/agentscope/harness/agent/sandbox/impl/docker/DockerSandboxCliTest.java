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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerSandboxCliTest {

    @Test
    void interruptedInspectDestroysCliWithoutDeletingRetainedContainer() throws Exception {
        DockerSandboxState state = new DockerSandboxState();
        state.setSessionId("session");
        state.setContainerId("retained");
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection");
        DockerSandbox sandbox = new DockerSandbox(state);
        InterruptedException interrupted = new InterruptedException("cancelled");
        CountDownLatch readers = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean daemonReaders = new AtomicBoolean(true);
        AtomicBoolean alive = new AtomicBoolean(true);
        Process inspect = mock(Process.class);
        when(inspect.getInputStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(inspect.getErrorStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(inspect.isAlive()).thenAnswer(invocation -> alive.get());
        when(inspect.waitFor(anyLong(), any(TimeUnit.class)))
                .thenAnswer(
                        invocation -> {
                            assertTrue(readers.await(5, TimeUnit.SECONDS));
                            throw interrupted;
                        });
        doAnswer(
                        invocation -> {
                            alive.set(false);
                            release.countDown();
                            return inspect;
                        })
                .when(inspect)
                .destroyForcibly();
        Process list = mock(Process.class);
        when(list.getInputStream())
                .thenReturn(
                        new ByteArrayInputStream("retained\n".getBytes(StandardCharsets.UTF_8)));
        when(list.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(list.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(list.exitValue()).thenReturn(0);
        List<String> commands = new ArrayList<>();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> {
                            List<?> command = (List<?>) context.arguments().get(0);
                            String operation = command.get(1).toString();
                            commands.add(operation);
                            when(builder.start())
                                    .thenReturn(operation.equals("ps") ? list : inspect);
                        })) {
            assertSame(interrupted, assertThrows(InterruptedException.class, sandbox::start));

            verify(inspect).destroyForcibly();
            assertTrue(daemonReaders.get());
            assertEquals(List.of("ps", "inspect"), commands);
            assertEquals("retained", state.getContainerId());
            assertTrue(state.isWorkspaceRootReady());
            assertEquals("projection", state.getWorkspaceProjectionHash());
        } finally {
            release.countDown();
        }
    }

    @Test
    void interruptedExecDestroysCliAndInterruptsReaders() throws Exception {
        DockerSandbox sandbox = new DockerSandbox(state("exec"));
        InterruptedException interrupted = new InterruptedException("cancelled");
        CountDownLatch ioStarted = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean daemonReaders = new AtomicBoolean(true);
        AtomicBoolean alive = new AtomicBoolean(true);
        Process exec = mock(Process.class);
        when(exec.getInputStream()).thenReturn(blockedStream(ioStarted, release, daemonReaders));
        when(exec.getErrorStream()).thenReturn(blockedStream(ioStarted, release, daemonReaders));
        when(exec.getOutputStream()).thenReturn(blockedOutput(ioStarted, release, daemonReaders));
        when(exec.isAlive()).thenAnswer(invocation -> alive.get());
        when(exec.waitFor(anyLong(), any(TimeUnit.class)))
                .thenAnswer(
                        invocation -> {
                            assertTrue(ioStarted.await(5, TimeUnit.SECONDS));
                            throw interrupted;
                        });
        doAnswer(
                        invocation -> {
                            alive.set(false);
                            release.countDown();
                            return exec;
                        })
                .when(exec)
                .destroyForcibly();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> {
                            when(builder.start()).thenReturn(exec);
                        })) {
            assertSame(
                    interrupted,
                    assertThrows(
                            InterruptedException.class, () -> sandbox.doExec(null, "echo hi", 1)));

            verify(exec).destroyForcibly();
            assertTrue(daemonReaders.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void timedOutPersistDestroysCliAndInterruptsReaders() throws Exception {
        DockerSandbox sandbox = new DockerSandbox(state("persist"));
        CountDownLatch readers = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean daemonReaders = new AtomicBoolean(true);
        AtomicBoolean alive = new AtomicBoolean(true);
        Process tar = mock(Process.class);
        when(tar.getInputStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(tar.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tar.isAlive()).thenAnswer(invocation -> alive.get());
        when(tar.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);
        doAnswer(
                        invocation -> {
                            alive.set(false);
                            release.countDown();
                            return tar;
                        })
                .when(tar)
                .destroyForcibly();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> {
                            when(builder.start()).thenReturn(tar);
                        })) {
            SandboxException.SandboxRuntimeException error =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            () -> sandbox.doPersistWorkspace());

            assertEquals(
                    io.agentscope.harness.agent.sandbox.SandboxErrorCode
                            .WORKSPACE_ARCHIVE_WRITE_ERROR,
                    error.getErrorCode());
            verify(tar).destroyForcibly();
            assertTrue(daemonReaders.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void persistStreamsArchiveToTempFileAndDeletesOnClose(@TempDir Path tempDir) throws Exception {
        AtomicReference<Path> createdArchive = new AtomicReference<>();
        DockerSandbox sandbox =
                new DockerSandbox(state("persist-stream")) {
                    @Override
                    Path createPersistTempFile() throws IOException {
                        Path path = Files.createTempFile(tempDir, "persist-test-", ".tar");
                        createdArchive.set(path);
                        return path;
                    }
                };
        byte[] payload = new byte[128 * 1024 + 37];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }

        Process tar = mock(Process.class);
        when(tar.getInputStream()).thenReturn(new ByteArrayInputStream(payload));
        when(tar.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tar.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(tar.exitValue()).thenReturn(0);

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> when(builder.start()).thenReturn(tar))) {
            InputStream archive = sandbox.doPersistWorkspace();
            assertNotNull(createdArchive.get());
            assertFalse(
                    archive instanceof ByteArrayInputStream,
                    "archive must stream from disk rather than buffering in JVM heap");

            byte[] read;
            try (archive) {
                read = archive.readAllBytes();
            }
            // Repeated close must be idempotent.
            archive.close();

            assertArrayEquals(payload, read);
            assertFalse(
                    Files.exists(createdArchive.get()),
                    "temporary tar archive must be deleted when the returned stream is closed");
        }
    }

    @Test
    void persistDeletesTempFileOnNonZeroExit(@TempDir Path tempDir) throws Exception {
        AtomicReference<Path> createdArchive = new AtomicReference<>();
        DockerSandbox sandbox =
                new DockerSandbox(state("persist-fail")) {
                    @Override
                    Path createPersistTempFile() throws IOException {
                        Path path = Files.createTempFile(tempDir, "persist-fail-", ".tar");
                        createdArchive.set(path);
                        return path;
                    }
                };
        Process tar = mock(Process.class);
        when(tar.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[] {1, 2, 3}));
        when(tar.getErrorStream())
                .thenReturn(
                        new ByteArrayInputStream(
                                "tar: permission denied".getBytes(StandardCharsets.UTF_8)));
        when(tar.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(tar.exitValue()).thenReturn(2);

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> when(builder.start()).thenReturn(tar))) {
            SandboxException.SandboxRuntimeException error =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            sandbox::doPersistWorkspace);

            assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR, error.getErrorCode());
            assertTrue(error.getMessage().contains("tar: permission denied"));
            assertNotNull(createdArchive.get());
            assertFalse(
                    Files.exists(createdArchive.get()),
                    "temporary tar archive must be cleaned up when tar exits non-zero");
        }
    }

    @Test
    void timedOutPersistCleansUpTempFile(@TempDir Path tempDir) throws Exception {
        AtomicReference<Path> createdArchive = new AtomicReference<>();
        DockerSandbox sandbox =
                new DockerSandbox(state("persist-timeout-cleanup")) {
                    @Override
                    Path createPersistTempFile() throws IOException {
                        Path path = Files.createTempFile(tempDir, "persist-timeout-", ".tar");
                        createdArchive.set(path);
                        return path;
                    }
                };
        CountDownLatch readers = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean daemonReaders = new AtomicBoolean(true);
        Process tar = mock(Process.class);
        when(tar.getInputStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(tar.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tar.waitFor(anyLong(), any(TimeUnit.class)))
                .thenAnswer(
                        invocation -> {
                            assertTrue(readers.await(5, TimeUnit.SECONDS));
                            return false;
                        });
        doAnswer(
                        invocation -> {
                            release.countDown();
                            return tar;
                        })
                .when(tar)
                .destroyForcibly();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> when(builder.start()).thenReturn(tar))) {
            SandboxException.SandboxRuntimeException error =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            sandbox::doPersistWorkspace);

            assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR, error.getErrorCode());
            verify(tar).destroyForcibly();
            assertNotNull(createdArchive.get());
            assertFalse(
                    Files.exists(createdArchive.get()),
                    "temporary tar archive must be cleaned up after timeout");
        } finally {
            release.countDown();
        }
    }

    @Test
    void persistDeletesTempFileWhenStdoutTransferFails(@TempDir Path tempDir) throws Exception {
        AtomicReference<Path> createdArchive = new AtomicReference<>();
        DockerSandbox sandbox =
                new DockerSandbox(state("persist-io-fail")) {
                    @Override
                    Path createPersistTempFile() throws IOException {
                        Path path = Files.createTempFile(tempDir, "persist-io-fail-", ".tar");
                        createdArchive.set(path);
                        return path;
                    }
                };
        InputStream failingStream =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("broken tar stream");
                    }
                };
        Process tar = mock(Process.class);
        when(tar.getInputStream()).thenReturn(failingStream);
        when(tar.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tar.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(tar.exitValue()).thenReturn(0);

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> when(builder.start()).thenReturn(tar))) {
            assertThrows(Exception.class, sandbox::doPersistWorkspace);
            assertNotNull(createdArchive.get());
            assertFalse(
                    Files.exists(createdArchive.get()),
                    "temporary tar archive must be cleaned up when stdout streaming fails");
        }
    }

    @Test
    void timedOutHydrateDestroysCli() throws Exception {
        DockerSandbox sandbox =
                new DockerSandbox(state("hydrate")) {
                    @Override
                    void runDockerCliBlocking(int timeoutSeconds, String... command) {
                        // The mkdir round trip is covered by other CLI tests.
                    }
                };
        AtomicBoolean alive = new AtomicBoolean(true);
        Process tar = mock(Process.class);
        when(tar.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        when(tar.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tar.isAlive()).thenAnswer(invocation -> alive.get());
        when(tar.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);
        doAnswer(
                        invocation -> {
                            alive.set(false);
                            return tar;
                        })
                .when(tar)
                .destroyForcibly();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> {
                            when(builder.start()).thenReturn(tar);
                        })) {
            SandboxException.SandboxRuntimeException error =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            () ->
                                    sandbox.doHydrateWorkspace(
                                            new ByteArrayInputStream(new byte[0])));

            assertEquals(
                    io.agentscope.harness.agent.sandbox.SandboxErrorCode
                            .WORKSPACE_ARCHIVE_READ_ERROR,
                    error.getErrorCode());
            verify(tar).destroyForcibly();
        }
    }

    private static DockerSandboxState state(String sessionId) {
        DockerSandboxState state = new DockerSandboxState();
        state.setSessionId(sessionId);
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.setRoot("/workspace");
        state.setWorkspaceSpec(workspace);
        state.setWorkspaceRoot("/workspace");
        state.setImage("ubuntu:22.04");
        state.setContainerId("retained");
        return state;
    }

    private static InputStream blockedStream(
            CountDownLatch readers, CountDownLatch release, AtomicBoolean daemonReaders) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                if (!Thread.currentThread().isDaemon()) {
                    daemonReaders.set(false);
                }
                readers.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return -1;
            }
        };
    }

    private static OutputStream blockedOutput(
            CountDownLatch writers, CountDownLatch release, AtomicBoolean daemonReaders) {
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                if (!Thread.currentThread().isDaemon()) {
                    daemonReaders.set(false);
                }
                writers.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        };
    }
}
