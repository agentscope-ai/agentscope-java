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

import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Runs the Apple Container CLI directly, without a host shell. */
class AppleContainerCli {

    private static final int OUTPUT_LIMIT_BYTES = 512 * 1024;
    private final String executable;

    AppleContainerCli() {
        this("container");
    }

    AppleContainerCli(String executable) {
        this.executable = executable;
    }

    void checkHost() {
        requireSupportedHost(
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                System.getProperty("os.arch"));
    }

    void checkCli() {
        // Older CLIs accept labels on create but cannot find those containers for cleanup.
        try {
            run(10, "list", "--all", "--label", "io.agentscope.session=probe", "--format", "json");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Apple Container CLI check interrupted",
                    e);
        } catch (SandboxException.ExecException e) {
            if (e.getStderr() != null && e.getStderr().contains("--label")) {
                throw new SandboxException.SandboxConfigurationException(
                        "'container list --label' requires Apple Container CLI 1.8.0 or later.", e);
            }
            throw new SandboxException.SandboxConfigurationException(
                    "Could not list Apple containers. Run 'container system start' and retry.", e);
        } catch (IOException e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR, "Apple Container CLI check failed", e);
        }
    }

    static void requireSupportedHost(String os, String version, String arch) {
        String major = version.split("\\.", 2)[0];
        if (!("Mac OS X".equalsIgnoreCase(os) || "macOS".equalsIgnoreCase(os))
                || !("aarch64".equalsIgnoreCase(arch) || "arm64".equalsIgnoreCase(arch))
                || !major.matches("[0-9]{1,3}")
                || Integer.parseInt(major) < 26) {
            throw new SandboxException.SandboxConfigurationException(
                    "Apple Container requires macOS 26 or later on Apple Silicon and a native"
                            + " ARM64 JVM");
        }
    }

    ExecResult run(int timeoutSeconds, String... arguments)
            throws IOException, InterruptedException {
        return run(List.of(arguments), timeoutSeconds, null, null);
    }

    /** Binary output bypasses the text capture limit. The caller owns both supplied streams. */
    ExecResult run(
            List<String> arguments, int timeoutSeconds, InputStream input, OutputStream output)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Apple Container command interrupted");
        }
        List<String> command = new ArrayList<>();
        command.add(executable);
        command.addAll(arguments);
        Process process;
        try {
            process = new ProcessBuilder(command).start();
        } catch (IOException e) {
            throw new SandboxException.SandboxConfigurationException(
                    "container CLI not found or not executable. Install Apple Container and add it"
                            + " to PATH.",
                    e);
        }

        // The fourth worker is only started to abort a blocked snapshot download.
        ExecutorService workers =
                Executors.newFixedThreadPool(
                        input instanceof ManagedSnapshot ? 4 : 3,
                        task -> {
                            Thread thread = new Thread(task, "sandbox-applecontainer-io");
                            thread.setDaemon(true);
                            return thread;
                        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        Object readLock = new Object();
        Future<?> stdin = null;
        try {
            Future<Capture> stderr = workers.submit(() -> capture(process.getErrorStream()));
            stdin =
                    workers.submit(
                            () -> {
                                try (OutputStream pipe = process.getOutputStream()) {
                                    if (input != null) {
                                        writeInput(input, pipe, workers, readLock);
                                    }
                                }
                                return null;
                            });
            Capture out = readOutput(process.getInputStream(), output, workers, deadline);
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new TimeoutException();
            }

            Capture err = stderr.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            ExecResult result =
                    new ExecResult(
                            process.exitValue(),
                            out.text(),
                            err.text(),
                            out.truncated() || err.truncated());
            // An early command failure may also break the stdin pipe. Preserve its exit status.
            if (!result.ok()) {
                throw new SandboxException.ExecException(result);
            }
            stdin.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            return result;
        } catch (TimeoutException e) {
            throw new SandboxException.ExecTimeoutException(arguments.get(0), timeoutSeconds, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new SandboxException.ExecStatusUnknownException(
                    "Apple Container I/O failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (input instanceof ManagedSnapshot snapshot && stdin != null && !stdin.isDone()) {
                snapshot.cancel(workers);
            }
            terminate(process, workers);
            if (!(input instanceof ManagedSnapshot)) {
                synchronized (readLock) {
                    // An in-flight read must finish before returning a caller-owned stream.
                }
            }
        }
    }

    /** The sandbox owns snapshots it opens itself, so cancellation can close their downloads. */
    static InputStream managedSnapshot(InputStream archive) {
        return new ManagedSnapshot(archive);
    }

    private static final class ManagedSnapshot extends FilterInputStream {
        private boolean cancelled;

        ManagedSnapshot(InputStream archive) {
            super(archive);
        }

        void cancel(ExecutorService workers) {
            // A remote stream's close can itself wait for the blocked read. Hand off ownership
            // so the enclosing try-with-resources never holds the sandbox lease waiting for it.
            cancelled = true;
            workers.execute(
                    () -> {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                            // Preserve the original transfer failure.
                        }
                    });
        }

        @Override
        public void close() throws IOException {
            if (!cancelled) {
                super.close();
            }
        }
    }

    private static void writeInput(
            InputStream input, OutputStream pipe, ExecutorService workers, Object readLock)
            throws IOException {
        byte[] buffer = new byte[64 * 1024];
        while (true) {
            int count;
            synchronized (readLock) {
                if (workers.isShutdown()) {
                    return;
                }
                count = input.read(buffer);
            }
            if (count == -1) {
                return;
            }
            pipe.write(buffer, 0, count);
        }
    }

    private static Capture readOutput(
            InputStream stream, OutputStream sink, ExecutorService workers, long deadline)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        if (sink == null) {
            return workers.submit(() -> capture(stream))
                    .get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        }

        // Only pipe reads run in the worker. A failed write must stop the CLI immediately,
        // and cancellation must never leave a worker writing into the caller's stream.
        byte[] buffer = new byte[64 * 1024];
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Apple Container download interrupted");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException();
            }
            int count =
                    workers.submit(() -> stream.read(buffer)).get(remaining, TimeUnit.NANOSECONDS);
            if (count == -1) {
                stream.close();
                return new Capture("", false);
            }
            sink.write(buffer, 0, count);
        }
    }

    private static Capture capture(InputStream stream) throws IOException {
        try (stream) {
            byte[] bytes = stream.readNBytes(OUTPUT_LIMIT_BYTES);
            // Keep reading even after truncation so a full pipe never stalls the command.
            boolean truncated = stream.transferTo(OutputStream.nullOutputStream()) > 0;
            return new Capture(new String(bytes, StandardCharsets.UTF_8), truncated);
        }
    }

    private static void terminate(Process process, ExecutorService workers) {
        boolean interrupted = Thread.interrupted();
        workers.shutdown();
        try {
            if (process.isAlive()) {
                // Give container exec time to forward SIGTERM to the guest's script wrapper.
                process.toHandle().destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
                }
            }
            workers.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            interrupted = true;
        } finally {
            workers.shutdownNow();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Capture(String text, boolean truncated) {}
}
