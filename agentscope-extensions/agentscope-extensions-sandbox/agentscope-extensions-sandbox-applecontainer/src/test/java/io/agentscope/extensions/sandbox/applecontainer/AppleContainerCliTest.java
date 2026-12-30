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
package io.agentscope.extensions.sandbox.applecontainer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AppleContainerCliTest {

    private static final int LIMIT = 512 * 1024;
    private static final String JAVA =
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
    private final AppleContainerCli cli =
            new AppleContainerCli(Path.of(System.getProperty("java.home"), "bin", JAVA).toString());

    private static List<String> fixture(String mode) throws URISyntaxException {
        Path classes =
                Path.of(Fixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return List.of("-cp", classes.toString(), Fixture.class.getName(), mode);
    }

    @ParameterizedTest
    @CsvSource({"Linux,6.12,aarch64", "Mac OS X,26.0,x86_64", "Mac OS X,15.4,arm64"})
    void rejectsUnsupportedHosts(String os, String version, String arch) {
        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> AppleContainerCli.requireSupportedHost(os, version, arch));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "arm64"})
    void acceptsAppleSiliconOnMacOs26(String arch) {
        AppleContainerCli.requireSupportedHost("Mac OS X", "26.0", arch);
    }

    private static AppleContainerCli failingProbe(SandboxException failure) {
        return new AppleContainerCli() {
            @Override
            void checkHost() {}

            @Override
            ExecResult run(int timeoutSeconds, String... arguments) {
                assertEquals(
                        List.of(
                                "list",
                                "--all",
                                "--label",
                                "io.agentscope.session=probe",
                                "--format",
                                "json"),
                        List.of(arguments));
                throw failure;
            }
        };
    }

    @Test
    void rejectsCliWithoutLabelFilteringBeforeAllocatingContainers() {
        var cause = new SandboxException.ExecException(64, "", "Unknown option '--label'");
        AppleContainerSandboxClient client = new AppleContainerSandboxClient(failingProbe(cause));
        SandboxException.SandboxConfigurationException failure =
                assertThrows(
                        SandboxException.SandboxConfigurationException.class,
                        () -> client.create(null, null, null));
        assertSame(cause, failure.getCause());
        assertTrue(failure.getMessage().contains("1.8.0"));
        assertTrue(failure.getMessage().contains("list --label"));
    }

    @Test
    void serviceFailureSuggestsStartingTheService() {
        var cause = new SandboxException.ExecException(1, "", "Service unavailable");
        var failure =
                assertThrows(
                        SandboxException.SandboxConfigurationException.class,
                        failingProbe(cause)::checkCli);
        assertSame(cause, failure.getCause());
        assertTrue(failure.getMessage().contains("container system start"));
        assertFalse(failure.getMessage().contains("1.8.0"));
    }

    @Test
    void preservesCliProbeTimeout() {
        var timeout = new SandboxException.ExecTimeoutException("list", 10);
        assertSame(
                timeout,
                assertThrows(
                        SandboxException.ExecTimeoutException.class,
                        failingProbe(timeout)::checkCli));
    }

    @Test
    void alreadyInterruptedCallerDoesNotStartProcess(@TempDir Path directory) {
        AppleContainerCli missing = new AppleContainerCli(directory.resolve("missing").toString());
        Thread.currentThread().interrupt();
        try {
            var failure =
                    assertThrows(SandboxException.SandboxRuntimeException.class, missing::checkCli);
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void missingCliPreservesInstallationHint(@TempDir Path directory) {
        AppleContainerCli missing = new AppleContainerCli(directory.resolve("missing").toString());
        SandboxException.SandboxConfigurationException failure =
                assertThrows(
                        SandboxException.SandboxConfigurationException.class, missing::checkCli);
        assertTrue(failure.getMessage().contains("container CLI not found"));
    }

    @Test
    void drainsBothPipesAndPreservesNonzeroExitEvenWhenStdinBreaks() {
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[2 * LIMIT]);
        SandboxException.ExecException failure =
                assertThrows(
                        SandboxException.ExecException.class,
                        () -> cli.run(fixture("fail"), 15, input, null));
        assertEquals(7, failure.getExitCode());
        assertTrue(failure.isTruncated());
        assertEquals("x".repeat(LIMIT), failure.getStdout());
        assertEquals(LIMIT, failure.getStderr().length());
        assertTrue(failure.getStderr().contains("finished stdout"));
    }

    @Test
    void exactLimitIsNotTruncated() throws Exception {
        ExecResult result = cli.run(fixture("limit"), 15, null, null);
        assertFalse(result.truncated());
        assertEquals("x".repeat(LIMIT), result.stdout());
    }

    @Test
    void streamsBinaryStdinAndStdoutWithoutTheTextLimit() throws Exception {
        byte[] bytes = new byte[2 * LIMIT + 1];
        new Random(42).nextBytes(bytes);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ExecResult result = cli.run(fixture("echo"), 15, new ByteArrayInputStream(bytes), output);
        assertFalse(result.truncated());
        assertEquals("", result.stdout());
        assertArrayEquals(bytes, output.toByteArray());
    }

    @Test
    void sinkFailurePropagatesBeforeChildExitsWithoutClosingOrFlushingSink() {
        ByteArrayOutputStream pid = new ByteArrayOutputStream();
        IOException failure = new IOException("sink failed");
        var sink =
                new FilterOutputStream(pid) {
                    boolean closed;
                    boolean flushed;

                    @Override
                    public void write(byte[] bytes, int off, int len) throws IOException {
                        out.write(bytes, off, len);
                        throw failure;
                    }

                    @Override
                    public void close() {
                        closed = true;
                    }

                    @Override
                    public void flush() {
                        flushed = true;
                    }
                };
        assertSame(
                failure,
                assertThrows(IOException.class, () -> cli.run(fixture("sleep"), 10, null, sink)));
        assertFalse(sink.closed);
        assertFalse(sink.flushed);
        assertChildReaped(pid);
    }

    @Test
    void snapshotTimeoutCannotBlockOnRemoteReadOrClose() throws Exception {
        CountDownLatch closing = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger closes = new AtomicInteger();
        InputStream remote =
                new FilterInputStream(InputStream.nullInputStream()) {
                    @Override
                    public int read(byte[] bytes, int off, int len) {
                        release.orTimeout(20, TimeUnit.SECONDS).join();
                        return -1;
                    }

                    @Override
                    public void close() {
                        closes.incrementAndGet();
                        closing.countDown();
                        release.orTimeout(20, TimeUnit.SECONDS).join();
                    }
                };
        FutureTask<Void> caller =
                new FutureTask<>(
                        () -> {
                            try (InputStream archive = AppleContainerCli.managedSnapshot(remote)) {
                                assertThrows(
                                        SandboxException.ExecTimeoutException.class,
                                        () -> cli.run(fixture("sleep"), 2, archive, null));
                            }
                            return null;
                        });
        new Thread(caller, "apple-container-snapshot-restore").start();
        try {
            assertTrue(closing.await(10, TimeUnit.SECONDS));
            caller.get(10, TimeUnit.SECONDS);
            assertEquals(1, closes.get());
        } finally {
            release.complete(null);
        }
    }

    @Test
    void interruptionWaitsForInFlightSourceReadWithoutClosingSource() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        var source =
                new FilterInputStream(new ByteArrayInputStream(new byte[] {1})) {
                    int reads;
                    boolean closed;

                    @Override
                    public int read(byte[] bytes, int off, int len) throws IOException {
                        reads++;
                        reading.countDown();
                        release.orTimeout(20, TimeUnit.SECONDS).join();
                        return super.read(bytes, off, len);
                    }

                    @Override
                    public void close() {
                        closed = true;
                    }
                };
        interruptDuringTransfer(source, null, reading, release);
        assertEquals(1, source.reads);
        assertFalse(source.closed);
    }

    @Test
    void interruptionWaitsForInFlightSinkWriteBeforeReturning() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        ByteArrayOutputStream pid =
                new ByteArrayOutputStream() {
                    @Override
                    public synchronized void write(byte[] bytes, int off, int len) {
                        writing.countDown();
                        // Model a blocking sink that preserves interruption but cannot abort a
                        // write.
                        release.orTimeout(20, TimeUnit.SECONDS).join();
                        super.write(bytes, off, len);
                    }
                };
        interruptDuringTransfer(null, pid, writing, release);
        assertChildReaped(pid);
    }

    private void interruptDuringTransfer(
            InputStream source,
            OutputStream sink,
            CountDownLatch started,
            CompletableFuture<Void> release)
            throws Exception {
        FutureTask<Boolean> result =
                new FutureTask<>(
                        () -> {
                            assertThrows(
                                    InterruptedException.class,
                                    () -> cli.run(fixture("sleep"), 15, source, sink));
                            return Thread.currentThread().isInterrupted();
                        });
        Thread caller = new Thread(result, "apple-container-interrupted-transfer");
        caller.start();
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            caller.interrupt();
            // Outlast the previous two-second executor shutdown grace period.
            caller.join(3_000);
            assertFalse(result.isDone(), "Returned while the caller's stream was still in use");
        } finally {
            release.complete(null);
        }
        assertTrue(result.get(10, TimeUnit.SECONDS), "Caller lost its interrupt flag");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void terminatesChildOnTimeoutOrInterruption(boolean interrupt) {
        Thread caller = Thread.currentThread();
        // Signal only after the child is running, independently of process startup latency.
        ByteArrayOutputStream pid =
                new ByteArrayOutputStream() {
                    @Override
                    public synchronized void write(byte[] bytes, int off, int len) {
                        super.write(bytes, off, len);
                        if (interrupt) {
                            caller.interrupt();
                        }
                    }
                };
        try {
            if (interrupt) {
                assertThrows(
                        InterruptedException.class, () -> cli.run(fixture("sleep"), 15, null, pid));
                assertTrue(caller.isInterrupted());
            } else {
                assertThrows(
                        SandboxException.ExecTimeoutException.class,
                        () -> cli.run(fixture("sleep"), 3, null, pid));
            }
        } finally {
            Thread.interrupted();
        }
        assertChildReaped(pid);
    }

    private static void assertChildReaped(ByteArrayOutputStream pid) {
        long child = Long.parseLong(pid.toString(StandardCharsets.UTF_8));
        assertFalse(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false));
    }

    /** Local subprocess fixture with no dependency on a shell or the container CLI. */
    public static class Fixture {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "fail" -> {
                    System.out.print("x".repeat(2 * LIMIT));
                    System.err.println("finished stdout");
                    System.err.print("e".repeat(2 * LIMIT));
                    System.exit(7);
                }
                case "limit" -> System.out.print("x".repeat(LIMIT));
                case "echo" -> System.in.transferTo(System.out);
                case "sleep" -> {
                    System.out.print(ProcessHandle.current().pid());
                    System.out.flush();
                    Thread.sleep(30_000);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }
}
