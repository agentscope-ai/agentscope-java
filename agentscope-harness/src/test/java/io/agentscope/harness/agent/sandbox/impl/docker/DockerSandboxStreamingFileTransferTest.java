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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

class DockerSandboxStreamingFileTransferTest {

    private static final int CONTENT_SIZE = 8 * 1024 * 1024;

    @Test
    void uploadStreamsBeforeReadingWholeInputAndPreservesMode() throws Exception {
        PipedInputStream archiveInput = new PipedInputStream(32 * 1024);
        PipedOutputStream archiveOutput = new PipedOutputStream(archiveInput);
        FakeProcess process = new FakeProcess(InputStream.nullInputStream(), archiveOutput);
        CountDownLatch firstPayload = new CountDownLatch(1);
        GeneratedInput content = new GeneratedInput(CONTENT_SIZE, firstPayload);
        CountingSink received = new CountingSink();
        AtomicReference<TarArchiveEntry> uploadedEntry = new AtomicReference<>();
        AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        Thread reader =
                daemon(
                        () -> {
                            try (TarArchiveInputStream tar =
                                    new TarArchiveInputStream(archiveInput)) {
                                uploadedEntry.set(tar.getNextEntry());
                                byte[] buffer = new byte[8192];
                                int read;
                                while ((read = tar.read(buffer)) != -1) {
                                    received.write(buffer, 0, read);
                                    firstPayload.countDown();
                                }
                                assertNull(tar.getNextEntry());
                                archiveInput.transferTo(OutputStream.nullOutputStream());
                                process.finish(0);
                            } catch (Throwable error) {
                                readerFailure.set(error);
                                process.finish(1);
                            }
                        });
        StreamingSandbox sandbox = new StreamingSandbox(process);

        sandbox.uploadFile("reports/with \"quotes\".bin", content, CONTENT_SIZE);
        reader.join(3000);

        assertNull(readerFailure.get());
        assertFalse(reader.isAlive());
        assertEquals(CONTENT_SIZE, received.count);
        assertEquals(content.checksum.getValue(), received.checksum.getValue());
        assertEquals("with \"quotes\".bin", uploadedEntry.get().getName());
        assertEquals(0644, uploadedEntry.get().getMode());
        assertEquals(CONTENT_SIZE, uploadedEntry.get().getSize());
        assertEquals(
                List.of("docker", "cp", "-", "container-1:/workspace/reports"),
                sandbox.transferCommand);
        assertTrue(
                sandbox.commands.contains(
                        List.of(
                                "docker",
                                "exec",
                                "container-1",
                                "mkdir",
                                "-p",
                                "/workspace/reports")));
        assertFalse(content.closed);
        assertTrue(process.stdin.closed);
        assertTrue(process.stdout.closed);
        assertTrue(process.stderr.closed);
    }

    @Test
    void downloadWritesBeforeEntireArchiveArrivesAndDoesNotCloseOrFlushSink() throws Exception {
        PipedInputStream archiveInput = new PipedInputStream(32 * 1024);
        PipedOutputStream archiveOutput = new PipedOutputStream(archiveInput);
        FakeProcess process = new FakeProcess(archiveInput, OutputStream.nullOutputStream());
        CountDownLatch firstWrite = new CountDownLatch(1);
        CountingSink sink = new CountingSink(firstWrite);
        GeneratedInput content = new GeneratedInput(CONTENT_SIZE, firstWrite);
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();
        Thread writer =
                daemon(
                        () -> {
                            try (TarArchiveOutputStream tar =
                                    new TarArchiveOutputStream(archiveOutput)) {
                                TarArchiveEntry entry = new TarArchiveEntry("result.bin");
                                entry.setSize(CONTENT_SIZE);
                                tar.putArchiveEntry(entry);
                                content.transferTo(tar);
                                tar.closeArchiveEntry();
                                tar.finish();
                            } catch (Throwable error) {
                                writerFailure.set(error);
                            } finally {
                                process.finish(writerFailure.get() == null ? 0 : 1);
                            }
                        });
        StreamingSandbox sandbox = new StreamingSandbox(process);

        sandbox.downloadFile("/workspace/result.bin", sink);
        writer.join(3000);

        assertNull(writerFailure.get());
        assertFalse(writer.isAlive());
        assertEquals(CONTENT_SIZE, sink.count);
        assertEquals(content.checksum.getValue(), sink.checksum.getValue());
        assertFalse(sink.closed);
        assertEquals(0, sink.flushes);
        assertEquals(
                List.of("docker", "cp", "container-1:/workspace/result.bin", "-"),
                sandbox.transferCommand);
        assertTrue(process.stdout.closed);
        assertTrue(process.stdin.closed);
        assertTrue(process.stderr.closed);
    }

    @Test
    void uploadPropagatesSourceFailureAndClosesOnlyProcessPipes() {
        IOException failure = new IOException("source failed");
        TrackingInput content =
                new TrackingInput(
                        new InputStream() {
                            @Override
                            public int read() throws IOException {
                                throw failure;
                            }
                        });
        FakeProcess process =
                new FakeProcess(InputStream.nullInputStream(), OutputStream.nullOutputStream());
        StreamingSandbox sandbox = new StreamingSandbox(process);

        assertSame(
                failure,
                assertThrows(IOException.class, () -> sandbox.uploadFile("a.bin", content, 1)));

        assertFalse(content.closed);
        assertTrue(process.destroyed);
        assertTrue(process.stdin.closed);
        assertTrue(process.stdout.closed);
        assertTrue(process.stderr.closed);
    }

    @Test
    void uploadAcceptsTarHeadersLargerThanEightGiB() throws Exception {
        long contentLength = 8L * 1024 * 1024 * 1024;
        IOException failure = new IOException("source failed");
        InputStream content =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                };
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        FakeProcess process = new FakeProcess(InputStream.nullInputStream(), archive);
        StreamingSandbox sandbox = new StreamingSandbox(process);

        assertSame(
                failure,
                assertThrows(
                        IOException.class,
                        () -> sandbox.uploadFile("large.bin", content, contentLength)));

        try (TarArchiveInputStream tar =
                new TarArchiveInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
            assertEquals(contentLength, tar.getNextEntry().getSize());
        }
    }

    @Test
    void downloadPropagatesSinkFailureAndDoesNotCloseOrFlushSink() throws Exception {
        IOException failure = new IOException("sink failed");
        CountingSink sink =
                new CountingSink() {
                    @Override
                    public void write(byte[] bytes, int offset, int length) throws IOException {
                        throw failure;
                    }
                };
        FakeProcess process =
                new FakeProcess(
                        new ByteArrayInputStream(archive("file.bin", new byte[] {1})),
                        OutputStream.nullOutputStream());
        StreamingSandbox sandbox = new StreamingSandbox(process);

        assertSame(
                failure,
                assertThrows(IOException.class, () -> sandbox.downloadFile("file.bin", sink)));

        assertFalse(sink.closed);
        assertEquals(0, sink.flushes);
        assertTrue(process.destroyed);
        assertTrue(process.stdout.closed);
    }

    @Test
    void uploadRejectsIncorrectLengthWithoutClosingInput() {
        for (long length : new long[] {0, 2}) {
            FakeProcess process =
                    new FakeProcess(InputStream.nullInputStream(), OutputStream.nullOutputStream());
            StreamingSandbox sandbox = new StreamingSandbox(process);
            TrackingInput content = new TrackingInput(new ByteArrayInputStream(new byte[] {1}));

            assertThrows(IOException.class, () -> sandbox.uploadFile("file.bin", content, length));

            assertFalse(content.closed);
            assertTrue(process.destroyed);
        }
    }

    @Test
    void invalidArgumentsAndPathsDoNotReadInputOrStartDocker() {
        FakeProcess process =
                new FakeProcess(InputStream.nullInputStream(), OutputStream.nullOutputStream());
        StreamingSandbox sandbox = new StreamingSandbox(process);
        GeneratedInput content = new GeneratedInput(16, null);
        CountingSink sink = new CountingSink();

        assertThrows(NullPointerException.class, () -> sandbox.uploadFile("file", null, 0));
        assertThrows(IllegalArgumentException.class, () -> sandbox.uploadFile("file", content, -1));
        assertThrows(
                IllegalArgumentException.class, () -> sandbox.uploadFile("../escape", content, 16));
        assertThrows(
                IllegalArgumentException.class, () -> sandbox.downloadFile("/etc/passwd", sink));
        assertThrows(
                IllegalArgumentException.class,
                () -> sandbox.downloadFile("file", (OutputStream) null));

        assertEquals(0, content.position);
        assertEquals(0, sink.count);
        assertNull(sandbox.transferCommand);
        assertTrue(sandbox.commands.isEmpty());
    }

    @Test
    void missingFileOrMultipleArchiveEntriesAreRejected() throws Exception {
        for (byte[] archive :
                List.of(new byte[0], archive("directory/", new byte[0]), multipleFiles())) {
            FakeProcess process =
                    new FakeProcess(
                            new ByteArrayInputStream(archive), OutputStream.nullOutputStream());
            process.finish(0);
            CountingSink sink = new CountingSink();

            assertThrows(
                    IOException.class,
                    () -> new StreamingSandbox(process).downloadFile("file.bin", sink));

            assertFalse(sink.closed);
            assertEquals(0, sink.flushes);
            assertTrue(process.stdout.closed);
        }
    }

    @Test
    void timeoutDestroysProcessAndReleasesPipesWithoutClosingSink() {
        PipedInputStream stalled = new PipedInputStream();
        try (PipedOutputStream writer = new PipedOutputStream(stalled)) {
            FakeProcess process = new FakeProcess(stalled, OutputStream.nullOutputStream());
            StreamingSandbox sandbox = new StreamingSandbox(process);
            sandbox.timeoutSeconds = 1;
            CountingSink sink = new CountingSink();
            long start = System.nanoTime();

            SandboxException.SandboxRuntimeException failure =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            () -> sandbox.downloadFile("file.bin", sink));

            assertEquals(SandboxErrorCode.WORKSPACE_START_ERROR, failure.getErrorCode());
            assertTrue(
                    Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4))
                            < 0);
            assertTrue(process.destroyed);
            assertTrue(process.stdout.closed);
            assertTrue(process.stdin.closed);
            assertTrue(process.stderr.closed);
            assertFalse(sink.closed);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void interruptionPreservesInterruptFlagAndStopsTransfer() throws Exception {
        PipedInputStream stalled = new PipedInputStream();
        try (PipedOutputStream writer = new PipedOutputStream(stalled)) {
            FakeProcess process = new FakeProcess(stalled, OutputStream.nullOutputStream());
            StreamingSandbox sandbox = new StreamingSandbox(process);
            CountingSink sink = new CountingSink();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread caller =
                    new Thread(
                            () -> {
                                try {
                                    sandbox.downloadFile("file.bin", sink);
                                } catch (Throwable error) {
                                    failure.set(error);
                                    interrupted.set(Thread.currentThread().isInterrupted());
                                }
                            });
            caller.start();
            assertTrue(sandbox.started.await(3, TimeUnit.SECONDS));
            caller.interrupt();
            caller.join(3000);

            assertFalse(caller.isAlive());
            assertInstanceOf(InterruptedException.class, failure.get());
            assertTrue(interrupted.get());
            assertTrue(process.destroyed);
            assertTrue(process.stdout.closed);
            assertFalse(sink.closed);
        }
    }

    private static byte[] archive(String name, byte[] content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
            TarArchiveEntry entry = new TarArchiveEntry(name);
            entry.setSize(content.length);
            tar.putArchiveEntry(entry);
            tar.write(content);
            tar.closeArchiveEntry();
            tar.finish();
        }
        return bytes.toByteArray();
    }

    private static byte[] multipleFiles() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
            for (String name : List.of("first", "second")) {
                TarArchiveEntry entry = new TarArchiveEntry(name);
                entry.setSize(0);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        return bytes.toByteArray();
    }

    private static Thread daemon(Runnable action) {
        Thread thread = new Thread(action, "docker-streaming-test-peer");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static final class StreamingSandbox extends DockerSandbox {
        final List<List<String>> commands = new ArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        final FakeProcess process;
        List<String> transferCommand;
        int timeoutSeconds = 5;

        StreamingSandbox(FakeProcess process) {
            super(state());
            this.process = process;
        }

        private static DockerSandboxState state() {
            DockerSandboxState state = new DockerSandboxState();
            state.setContainerId("container-1");
            state.setWorkspaceRoot("/workspace");
            state.setWorkspaceSpec(new WorkspaceSpec());
            return state;
        }

        @Override
        void runDockerCliBlocking(int timeoutSeconds, String... command) {
            commands.add(List.of(command));
        }

        @Override
        Process startFileTransferProcess(String... command) {
            transferCommand = List.of(command);
            started.countDown();
            return process;
        }

        @Override
        int fileTransferTimeoutSeconds() {
            return timeoutSeconds;
        }
    }

    private static final class FakeProcess extends Process {
        final TrackingInput stdout;
        final TrackingInput stderr = new TrackingInput(InputStream.nullInputStream());
        final TrackingOutput stdin;
        final CountDownLatch finished = new CountDownLatch(1);
        volatile boolean destroyed;
        volatile int exitCode;

        FakeProcess(InputStream stdout, OutputStream stdin) {
            this.stdout = new TrackingInput(stdout);
            this.stdin = new TrackingOutput(stdin);
        }

        void finish(int exitCode) {
            this.exitCode = exitCode;
            finished.countDown();
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        @Override
        public int waitFor() throws InterruptedException {
            finished.await();
            return exitCode;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return finished.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (isAlive()) throw new IllegalThreadStateException();
            return exitCode;
        }

        @Override
        public boolean isAlive() {
            return finished.getCount() != 0;
        }

        @Override
        public void destroy() {
            destroyed = true;
            finish(137);
        }

        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }
    }

    private static final class TrackingInput extends FilterInputStream {
        boolean closed;

        TrackingInput(InputStream input) {
            super(input);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static final class TrackingOutput extends FilterOutputStream {
        boolean closed;

        TrackingOutput(OutputStream output) {
            super(output);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static class CountingSink extends OutputStream {
        final CRC32 checksum = new CRC32();
        final CountDownLatch firstWrite;
        long count;
        boolean closed;
        int flushes;

        CountingSink() {
            this(null);
        }

        CountingSink(CountDownLatch firstWrite) {
            this.firstWrite = firstWrite;
        }

        @Override
        public void write(int value) {
            checksum.update(value);
            count++;
            if (firstWrite != null) firstWrite.countDown();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            checksum.update(bytes, offset, length);
            count += length;
            if (firstWrite != null) firstWrite.countDown();
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void flush() {
            flushes++;
        }
    }

    private static final class GeneratedInput extends InputStream {
        final CRC32 checksum = new CRC32();
        final int length;
        final CountDownLatch firstPayload;
        int position;
        boolean closed;

        GeneratedInput(int length, CountDownLatch firstPayload) {
            this.length = length;
            this.firstPayload = firstPayload;
        }

        @Override
        public int read(byte[] bytes, int offset, int requested) throws IOException {
            if (position == length) return -1;
            if (position >= 8192 && firstPayload != null) {
                try {
                    if (!firstPayload.await(3, TimeUnit.SECONDS))
                        throw new IOException(
                                "Transfer buffered the input before forwarding its first bytes");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            int read = Math.min(requested, length - position);
            for (int index = 0; index < read; index++)
                bytes[offset + index] = (byte) ((position + index) % 251);
            checksum.update(bytes, offset, read);
            position += read;
            return read;
        }

        @Override
        public int read() {
            if (position == length) return -1;
            int value = position++ % 251;
            checksum.update(value);
            return value;
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("Streaming must not call readAllBytes");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
