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
package io.agentscope.core.tool.coding;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Built-in tool that executes PowerShell commands and returns their output.
 *
 * <p>Commands run without loading the user's PowerShell profile and without persisting session
 * state between calls. Scripts are wrapped in a runspace pipeline and passed through
 * {@code -EncodedCommand} as UTF-16LE Base64 so quotes and non-ASCII text survive Windows argv
 * quoting. PowerShell's CLIXML stderr stream is decoded back into readable text before returning.
 *
 * <p>The PowerShell executable is resolved once and cached, preferring {@code pwsh} and falling
 * back to {@code powershell.exe}. Callers that already configured a shell (for example a harness
 * local shell path) can pass that executable explicitly to the constructor instead of relying on
 * detection.
 *
 * <p>In the agent's permission flow this tool returns {@link PermissionBehavior#ASK} because
 * PowerShell command validation is not enabled; allow rules and bypass modes may still override
 * that decision. Hosts calling {@link #callAsync} directly must authorize the command themselves.
 */
public class PowerShellTool extends ToolBase {

    public static final String NAME = "PowerShell";

    private static final int DEFAULT_TIMEOUT_MS = 120_000;
    private static final int MAX_TIMEOUT_MS = 600_000;
    private static final int DEFAULT_MAX_OUTPUT_CHARS = 30_000;

    private static final long PROBE_TIMEOUT_MS = 10_000;
    private static final List<String> SHELL_CANDIDATES = List.of("pwsh", "powershell.exe");
    private static final String SINGLE_QUOTES = "'\u2018\u2019\u201a\u201b";
    private static final long STREAM_DRAIN_TIMEOUT_SECONDS = 5;
    private static final int MAX_CAPTURE_BYTES_PER_STREAM = 1024 * 1024;

    private static final Logger logger = LoggerFactory.getLogger(PowerShellTool.class);

    private static final ExecutorService STREAM_READER_POOL =
            Executors.newCachedThreadPool(
                    new ThreadFactory() {
                        private final AtomicInteger counter = new AtomicInteger(0);

                        @Override
                        public Thread newThread(Runnable r) {
                            Thread thread =
                                    new Thread(
                                            r,
                                            "PowerShellTool-StreamReader-"
                                                    + counter.incrementAndGet());
                            thread.setDaemon(true);
                            return thread;
                        }
                    });

    private static final String DESCRIPTION =
            """
            Executes a PowerShell command and returns its output.

            Each command starts in the configured working directory, but PowerShell
            session state does not persist between commands. Commands run without
            loading the user's PowerShell profile.

            IMPORTANT: Avoid using this tool for filesystem operations when a dedicated
            tool can accomplish the task. Prefer the dedicated tools because their calls
            are easier for the user to review and authorize:

             - File search: Use the dedicated file-search tool (NOT Get-ChildItem)
             - Content search: Use the dedicated content-search tool (NOT Select-String)
             - Read files: Use the dedicated read tool (NOT Get-Content)
             - Edit files: Use the dedicated edit tool
             - Write files: Use the dedicated write tool (NOT Set-Content or Out-File)
             - Communication: Output text directly (NOT Write-Output)

            # Instructions
             - Verify the parent directory before creating new directories or files.
             - Quote paths containing spaces, for example: Get-Item "path with spaces".
             - Prefer absolute paths and avoid Set-Location so the working directory is
               clear in every command.
             - You may specify an optional timeout in milliseconds (up to 600000ms /
               10 minutes). The default timeout is 120000ms (2 minutes).
             - Write a concise description of what the command does. Include more context
               for pipelines, uncommon parameters, or commands with side effects.
             - Run independent commands in parallel tool calls. Keep dependent commands
               together and use PowerShell-native error handling when later work depends
               on earlier work succeeding.
             - Prefer new git commits over amending existing commits. Avoid destructive
               git operations and never bypass hooks unless the user explicitly asks.\
            """;

    private static final String POWERSHELL_WRAPPER =
            """
            $ProgressPreference = 'SilentlyContinue'
            $command = '__COMMAND__'
            $runspace = [RunspaceFactory]::CreateRunspace($Host)
            $runspace.ApartmentState = $Host.Runspace.ApartmentState
            $runspace.Open()
            $session = $runspace.SessionStateProxy
            $session.PSVariable.Set((Get-Variable PROFILE))
            $utf8 = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
            $session.SetVariable('OutputEncoding', $utf8)
            $session.SetVariable('ProgressPreference', $ProgressPreference)
            # History preserves $? after Invoke().
            $pipeline = $runspace.CreatePipeline($command, $true)
            $pipeline.Commands[0].MergeMyResults('Error', 'Output')
            $pipeline.Commands.Add('Out-Default')
            try {
                $null = $pipeline.Invoke()
            } catch [System.Management.Automation.ParseException] {
                $diagnostic = $_.Exception.Message
                # The pipeline can drop source extents for incomplete input.
                try { [void][ScriptBlock]::Create($command) }
                catch { $diagnostic = $_.Exception.InnerException.Message }
                [Console]::Error.WriteLine($diagnostic)
                exit 1
            } catch {
                $record = $pipeline.PipelineStateInfo.Reason.ErrorRecord
                if ($record) {
                    $Host.UI.WriteErrorLine(($record | Out-String).TrimEnd())
                    exit 1
                }
                throw $_.Exception.InnerException
            }
            if (-not $session.GetVariable('?')) {
                Write-Error 'Command failed' -ErrorAction Ignore
            }
            """;

    private final Path workingDirectory;
    private final String configuredExecutable;
    private final Integer maxOutputChars;
    private final ExecutableProbe probe;
    private final ReentrantLock resolutionLock = new ReentrantLock();
    private volatile String resolvedExecutable;

    /** Creates a tool using the current directory and the detected PowerShell executable. */
    public PowerShellTool() {
        this(null, null, DEFAULT_MAX_OUTPUT_CHARS);
    }

    /**
     * Creates a tool that runs commands in {@code workingDirectory}.
     *
     * @param workingDirectory working directory for each command, or {@code null} for the current
     *     directory
     */
    public PowerShellTool(Path workingDirectory) {
        this(workingDirectory, null, DEFAULT_MAX_OUTPUT_CHARS);
    }

    /**
     * Creates a tool with an explicit PowerShell executable instead of detection.
     *
     * @param workingDirectory working directory for each command, or {@code null} for the current
     *     directory
     * @param executable PowerShell executable path or name, or {@code null} / blank to detect
     *     {@code pwsh} and then {@code powershell.exe}
     */
    public PowerShellTool(Path workingDirectory, String executable) {
        this(workingDirectory, executable, DEFAULT_MAX_OUTPUT_CHARS);
    }

    /**
     * Creates a fully configured PowerShell tool.
     *
     * @param workingDirectory working directory for each command, or {@code null} for the current
     *     directory
     * @param executable PowerShell executable path or name, or {@code null} / blank to detect
     *     {@code pwsh} and then {@code powershell.exe}
     * @param maxOutputChars maximum Unicode code points in the output or diagnostic body, excluding
     *     status notices; {@code null} disables this limit. Capture retains at most 1 MiB per stream.
     */
    public PowerShellTool(Path workingDirectory, String executable, Integer maxOutputChars) {
        this(workingDirectory, executable, maxOutputChars, null);
    }

    PowerShellTool(
            Path workingDirectory,
            String executable,
            Integer maxOutputChars,
            ExecutableProbe probe) {
        super(
                ToolBase.builder()
                        .name(NAME)
                        .description(DESCRIPTION)
                        .inputSchema(inputSchema())
                        .readOnly(false)
                        .concurrencySafe(false));
        if (maxOutputChars != null && maxOutputChars <= 0) {
            throw new IllegalArgumentException(
                    "maxOutputChars must be a positive integer or null, got "
                            + maxOutputChars
                            + ".");
        }
        this.workingDirectory =
                workingDirectory != null ? workingDirectory.toAbsolutePath().normalize() : null;
        this.configuredExecutable =
                executable == null || executable.isBlank() ? null : executable.trim();
        this.maxOutputChars = maxOutputChars;
        this.probe = probe != null ? probe : this::probeExecutable;
    }

    private static Map<String, Object> inputSchema() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "command",
                        Map.of(
                                "type",
                                "string",
                                "description",
                                "The PowerShell command to execute."),
                        "description",
                        Map.of(
                                "type",
                                "string",
                                "description",
                                "Clear, concise description of what this command does."),
                        "timeout",
                        Map.of(
                                "type",
                                "integer",
                                "description",
                                "Optional timeout in milliseconds (default: 120000, max: 600000)",
                                "default",
                                DEFAULT_TIMEOUT_MS,
                                "maximum",
                                MAX_TIMEOUT_MS,
                                "minimum",
                                1)),
                "required",
                List.of("command"));
    }

    @Override
    public boolean isTimeoutManaged() {
        return true;
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(
            Map<String, Object> toolInput, PermissionContextState context) {
        return Mono.just(
                PermissionDecision.builder()
                        .behavior(PermissionBehavior.ASK)
                        .message("Execute PowerShell command")
                        .decisionReason("PowerShell command validation is not enabled")
                        .build());
    }

    @Override
    public List<PermissionRule> generateSuggestions(Map<String, Object> toolInput) {
        return List.of();
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Map<String, Object> input = param.getInput();
        Object rawCommand = input.get("command");
        if (!(rawCommand instanceof String command)) {
            return Mono.just(diagnostic("Error: command must be a string"));
        }
        Object rawTimeout = input.get("timeout");
        int timeoutMs;
        if (rawTimeout == null) {
            timeoutMs = DEFAULT_TIMEOUT_MS;
        } else {
            if (!(rawTimeout instanceof Number number)
                    || !Double.isFinite(number.doubleValue())
                    || number.doubleValue() != Math.rint(number.doubleValue())) {
                return Mono.just(
                        diagnostic("Error: timeout must be an integer number of milliseconds"));
            }
            long requested = number.longValue();
            if (requested < 1) {
                return Mono.just(
                        diagnostic("Error: timeout must be at least 1ms, got: " + requested + "."));
            }
            timeoutMs = clampTimeout(requested);
        }
        int effectiveTimeoutMs = timeoutMs;
        return Mono.fromCallable(() -> execute(command, effectiveTimeoutMs))
                .subscribeOn(Schedulers.boundedElastic());
    }

    static int clampTimeout(long requestedMs) {
        return (int) Math.min(requestedMs, MAX_TIMEOUT_MS);
    }

    private ToolResultBlock execute(String command, int timeoutMs) {
        String encodedCommand = encodeCommand(command);
        try {
            String executable = resolveExecutable();
            ProcessResult result =
                    runProcess(
                            List.of(
                                    executable,
                                    "-NoLogo",
                                    "-NoProfile",
                                    "-NonInteractive",
                                    "-EncodedCommand",
                                    encodedCommand),
                            timeoutMs,
                            true);
            return formatResult(result, command, timeoutMs);
        } catch (IOException e) {
            return diagnostic("Command failed: " + command + "\nError: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return diagnostic(
                    "Command failed: " + command + "\nError: Command execution was interrupted");
        }
    }

    ToolResultBlock formatResult(ProcessResult result, String command, int timeoutMs) {
        String stdout =
                normalizeNewlines(new String(result.stdout().bytes(), StandardCharsets.UTF_8));
        String stderr = normalizeNewlines(ClixmlDecoder.decode(result.stderr().bytes()));
        String notice = result.stdout().notice("stdout") + result.stderr().notice("stderr");
        if (result.timedOut() || !result.drained() || result.exitCode() != 0) {
            String reason =
                    result.timedOut()
                            ? "Command timed out after " + timeoutMs + "ms: " + command
                            : "Command failed: " + command;
            if (result.timedOut() && stdout.isEmpty() && stderr.isEmpty()) {
                return errorResult(notice + truncateFailure(reason, maxOutputChars, false));
            }
            return errorResult(notice + formatFailure(reason, stdout, stderr, maxOutputChars));
        }
        String separator = stdout.isEmpty() || stderr.isEmpty() ? "" : "\n";
        return ToolResultBlock.success(
                notice + truncateOutput(stdout + separator + stderr, maxOutputChars));
    }

    String resolveExecutable() throws IOException, InterruptedException {
        if (configuredExecutable != null) {
            return configuredExecutable;
        }
        String resolved = resolvedExecutable;
        if (resolved != null) {
            return resolved;
        }
        resolutionLock.lockInterruptibly();
        try {
            resolved = resolvedExecutable;
            if (resolved != null) {
                return resolved;
            }
            for (String candidate : SHELL_CANDIDATES) {
                if (probe.canRun(candidate)) {
                    resolvedExecutable = candidate;
                    return candidate;
                }
            }
        } finally {
            resolutionLock.unlock();
        }
        // Failures are not cached so installing PowerShell later works without a restart.
        throw new IOException(
                "PowerShell executable not found. Install PowerShell 7 (\"pwsh\") or ensure"
                        + " \"powershell.exe\" is on PATH.");
    }

    boolean probeExecutable(String executable) throws InterruptedException {
        try {
            ProcessResult probeResult =
                    runProcess(
                            List.of(
                                    executable,
                                    "-NoLogo",
                                    "-NoProfile",
                                    "-NonInteractive",
                                    "-Command",
                                    "exit 0"),
                            PROBE_TIMEOUT_MS,
                            false);
            // A timed-out probe falls through to the next shell.
            return !probeResult.timedOut() && probeResult.drained() && probeResult.exitCode() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private ProcessResult runProcess(
            List<String> command, long timeoutMs, boolean useWorkingDirectory)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command);
        if (useWorkingDirectory && workingDirectory != null) {
            builder.directory(workingDirectory.toFile());
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        Process process = builder.start();
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // The process already exited; stdin is irrelevant.
        }
        PipeReader stdout = new PipeReader(process.getInputStream());
        PipeReader stderr = new PipeReader(process.getErrorStream());
        Future<?> out = STREAM_READER_POOL.submit(stdout::drain);
        Future<?> err = STREAM_READER_POOL.submit(stderr::drain);
        try {
            boolean timedOut = !process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (timedOut) {
                terminateProcess(process);
            }
            long deadline =
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(STREAM_DRAIN_TIMEOUT_SECONDS);
            return new ProcessResult(
                    timedOut ? -1 : process.exitValue(),
                    stdout.snapshot(out, deadline),
                    stderr.snapshot(err, deadline),
                    timedOut);
        } catch (InterruptedException e) {
            terminateProcess(process);
            stdout.stop(out);
            stderr.stop(err);
            throw e;
        }
    }

    private static void terminateProcess(Process process) {
        try (var descendants = process.descendants()) {
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
        // Process.destroyForcibly() can close the pipes before readers collect pending output.
        process.toHandle().destroyForcibly();
    }

    static final class PipeReader {
        private final InputStream stream;
        private final ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        private boolean truncated;

        PipeReader(InputStream stream) {
            this.stream = stream;
        }

        Void drain() throws IOException {
            byte[] chunk = new byte[8192];
            try (stream) {
                int n;
                while ((n = stream.read(chunk)) != -1) {
                    synchronized (this) {
                        int keep = Math.min(n, MAX_CAPTURE_BYTES_PER_STREAM - prefix.size());
                        prefix.write(chunk, 0, keep);
                        truncated |= keep < n;
                    }
                }
            }
            return null;
        }

        CapturedPipe snapshot(Future<?> future, long deadline) throws InterruptedException {
            String failure = null;
            try {
                future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                failure = "drain timed out";
                stop(future);
            } catch (ExecutionException e) {
                failure = "read failed";
                logger.warn("Failed to drain PowerShell output stream", e.getCause());
            }
            synchronized (this) {
                return new CapturedPipe(prefix.toByteArray(), truncated, failure);
            }
        }

        void stop(Future<?> future) {
            future.cancel(true);
            // A process stream close can contend with a blocked read. Don't block the caller.
            STREAM_READER_POOL.execute(() -> closeQuietly(stream));
        }
    }

    record CapturedPipe(byte[] bytes, boolean truncated, String failure) {
        String notice(String name) {
            String cap = truncated ? "[" + name + " truncated at 1 MiB]\n" : "";
            return failure == null ? cap : cap + "[Incomplete " + name + ": " + failure + "]\n";
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Stream cleanup is best effort.
        }
    }

    private ToolResultBlock diagnostic(String text) {
        return errorResult(truncateFailure(text, maxOutputChars, false));
    }

    private static ToolResultBlock errorResult(String text) {
        return ToolResultBlock.text(text).withState(ToolResultState.ERROR);
    }

    static String encodeCommand(String command) {
        return Base64.getEncoder()
                .encodeToString(buildScript(command).getBytes(StandardCharsets.UTF_16LE));
    }

    static String buildScript(String command) {
        return POWERSHELL_WRAPPER.replace("__COMMAND__", escapeSingleQuotes(command));
    }

    private static String escapeSingleQuotes(String command) {
        StringBuilder escaped = new StringBuilder(command.length());
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            escaped.append(c);
            if (SINGLE_QUOTES.indexOf(c) >= 0) {
                // PowerShell also accepts curly single quotes as string delimiters.
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    static String truncateOutput(String text, Integer maxChars) {
        if (maxChars == null) {
            return text;
        }
        int length = text.codePointCount(0, text.length());
        if (length <= maxChars) {
            return text;
        }
        return "[Output truncated: showing the first "
                + maxChars
                + " of "
                + length
                + " characters. To see the rest, write the output to a file and read the part you"
                + " need.]\n"
                + text.substring(0, text.offsetByCodePoints(0, maxChars));
    }

    static String formatCommandFailure(
            String command, String stdout, String stderr, Integer maxChars) {
        return formatFailure("Command failed: " + command, stdout, stderr, maxChars);
    }

    private static String formatFailure(
            String reason, String stdout, String stderr, Integer maxChars) {
        StringBuilder message = new StringBuilder(reason).append("\n");
        if (!stdout.isEmpty()) {
            message.append("\nStdout:\n").append(stdout);
        }
        if (!stderr.isEmpty()) {
            message.append("\nStderr:\n").append(stderr);
        }
        return truncateFailure(
                message.toString(), maxChars, !stdout.isEmpty() || !stderr.isEmpty());
    }

    private static String truncateFailure(String formatted, Integer maxChars, boolean hasOutput) {
        if (maxChars == null) {
            return formatted;
        }
        int length = formatted.codePointCount(0, formatted.length());
        if (length <= maxChars) {
            return formatted;
        }
        String hint =
                hasOutput
                        ? " To see the rest of the command output, write it to a file and read the"
                                + " part you need."
                        : "";
        return "[Failure message truncated: showing the first "
                + maxChars
                + " of "
                + length
                + " characters."
                + hint
                + "]\n"
                + formatted.substring(0, formatted.offsetByCodePoints(0, maxChars));
    }

    /** Resolves whether a candidate PowerShell executable can run. */
    @FunctionalInterface
    interface ExecutableProbe {
        boolean canRun(String executable) throws InterruptedException;
    }

    record ProcessResult(int exitCode, CapturedPipe stdout, CapturedPipe stderr, boolean timedOut) {
        boolean drained() {
            return stdout.failure() == null && stderr.failure() == null;
        }
    }
}
