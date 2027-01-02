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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class PowerShellToolTest {

    @TempDir Path tempDir;

    private static ToolResultBlock call(PowerShellTool tool, Map<String, Object> input) {
        return tool.callAsync(ToolCallParam.builder().input(input).build()).block();
    }

    private static String text(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private Path posixScript(String name, String body) throws IOException {
        Path script = tempDir.resolve(name);
        Files.writeString(script, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }

    private static void assumePowerShellAvailable() {
        try {
            new PowerShellTool().resolveExecutable();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Assumptions.abort("PowerShell is not installed: " + e.getMessage());
        }
    }

    @Test
    void exposesNameSchemaAndSafetyFlags() {
        PowerShellTool tool = new PowerShellTool();

        assertEquals("PowerShell", tool.getName());
        assertFalse(tool.isReadOnly());
        assertFalse(tool.isConcurrencySafe());
        assertFalse(tool.isExternalTool());
        assertFalse(tool.isStateInjected());
        assertFalse(tool.isMcp());

        Map<String, Object> schema = tool.getParameters();
        assertEquals("object", schema.get("type"));
        assertEquals(List.of("command"), schema.get("required"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        assertEquals(Set.of("command", "description", "timeout"), properties.keySet());
        @SuppressWarnings("unchecked")
        Map<String, Object> timeout = (Map<String, Object>) properties.get("timeout");
        assertEquals("integer", timeout.get("type"));
        assertEquals(120_000, timeout.get("default"));
        assertEquals(600_000, timeout.get("maximum"));
        assertEquals(1, timeout.get("minimum"));
    }

    @Test
    void permissionDefaultsToAskWithoutSuggestions() {
        PowerShellTool tool = new PowerShellTool();

        PermissionDecision decision =
                tool.checkPermissions(Map.of("command", "Get-Date"), null).block();

        assertEquals(PermissionBehavior.ASK, decision.getBehavior());
        assertEquals("Execute PowerShell command", decision.getMessage());
        assertEquals("PowerShell command validation is not enabled", decision.getDecisionReason());
        assertTrue(tool.generateSuggestions(Map.of("command", "Get-Date")).isEmpty());
    }

    @Test
    void rejectsMissingCommandAndInvalidTimeout() {
        PowerShellTool tool = new PowerShellTool(tempDir, "unused-executable");

        ToolResultBlock missing = call(tool, Map.of());
        assertEquals(ToolResultState.ERROR, missing.getState());
        assertEquals("Error: command must be a string", text(missing));

        ToolResultBlock fractional = call(tool, Map.of("command", "Get-Date", "timeout", 1.5));
        assertEquals(ToolResultState.ERROR, fractional.getState());
        assertEquals("Error: timeout must be an integer number of milliseconds", text(fractional));

        ToolResultBlock zero = call(tool, Map.of("command", "Get-Date", "timeout", 0));
        assertEquals(ToolResultState.ERROR, zero.getState());
        assertEquals("Error: timeout must be at least 1ms, got: 0.", text(zero));

        ToolResultBlock negative = call(tool, Map.of("command", "Get-Date", "timeout", -5));
        assertEquals(ToolResultState.ERROR, negative.getState());
        assertEquals("Error: timeout must be at least 1ms, got: -5.", text(negative));
    }

    @Test
    void clampsTimeoutToTenMinutes() {
        assertEquals(1, PowerShellTool.clampTimeout(1));
        assertEquals(120_000, PowerShellTool.clampTimeout(120_000));
        assertEquals(600_000, PowerShellTool.clampTimeout(1_000_000));
    }

    @Test
    void rejectsNonPositiveMaxOutputChars() {
        assertThrows(IllegalArgumentException.class, () -> new PowerShellTool(null, null, 0));
        assertThrows(IllegalArgumentException.class, () -> new PowerShellTool(null, null, -1));
        new PowerShellTool(null, null, null);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void invalidTimeoutIsRejectedBeforeExecution() throws IOException {
        Path marker = tempDir.resolve("ran");
        Path fake = posixScript("fake-pwsh", "touch '" + marker + "'");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());

        ToolResultBlock result = call(tool, Map.of("command", "Get-Date", "timeout", 0));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertFalse(Files.exists(marker));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void successfulExecutionMergesStderrAndNormalizesNewlines() throws IOException {
        Path fake =
                posixScript(
                        "fake-pwsh", "printf 'hello\\r\\nworld\\r\\n'\nprintf 'note\\r\\n' >&2");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());

        ToolResultBlock result = call(tool, Map.of("command", "Write-Output 'hello'"));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("hello\nworld\n\nnote\n", text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void passesEncodedCommandAndPowerShellFlags() throws IOException {
        Path argsFile = tempDir.resolve("args.txt");
        Path fake = posixScript("fake-pwsh", "printf '%s\\n' \"$@\" > '" + argsFile + "'");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());
        String command = "Get-Item 'C:\\temp'";

        ToolResultBlock result = call(tool, Map.of("command", command));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        List<String> args = Files.readAllLines(argsFile);
        assertEquals(
                List.of("-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand"),
                args.subList(0, 4));
        byte[] scriptBytes = Base64.getDecoder().decode(args.get(4));
        assertArrayEquals(
                PowerShellTool.buildScript(command).getBytes(StandardCharsets.UTF_16LE),
                scriptBytes);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void failingCommandFormatsDecodedClixmlStderr() throws IOException {
        Path fake =
                posixScript(
                        "fake-pwsh",
                        "printf 'partial\\r\\n'\n"
                                + "printf '#< CLIXML\\n<Objs Version=\"1.1.0.1\""
                                + " xmlns=\"http://schemas.microsoft.com/powershell/2004/04\">"
                                + "<S S=\"Error\">boom_x000D__x000A_</S></Objs>' >&2\n"
                                + "exit 3");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());
        String command = "Get-Item missing";

        ToolResultBlock result = call(tool, Map.of("command", command));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "Command failed: " + command + "\n\nStdout:\npartial\n\nStderr:\nboom\n",
                text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void commandCanFinishAfterOrdinaryToolkitTimeout() throws IOException {
        Path fake = posixScript("fake-pwsh", "sleep 0.2\nprintf done");
        Toolkit toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .executionConfig(
                                        ExecutionConfig.builder()
                                                .timeout(Duration.ofMillis(50))
                                                .build())
                                .build());
        toolkit.registerTool(new PowerShellTool(tempDir, fake.toString()));
        Map<String, Object> input = Map.of("command", "Write-Output done", "timeout", 600_000);
        ToolUseBlock call = ToolUseBlock.builder().id("ps").name("PowerShell").input(input).build();

        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(call).input(input).build())
                        .block(Duration.ofSeconds(5));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("done", text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void timeoutKillsProcessAndReturnsError() throws IOException {
        Path fake = posixScript("fake-pwsh", "exec sleep 30");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());

        ToolResultBlock result = call(tool, Map.of("command", "Start-Sleep 30", "timeout", 200));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("Command timed out after 200ms: Start-Sleep 30", text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void cancellingRunningCommandTerminatesDirectChild() throws Exception {
        Path fake =
                posixScript("fake-pwsh", "echo $$ > pid.tmp && mv pid.tmp pid && exec sleep 60");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString());
        var call = ToolCallParam.builder().input(Map.of("command", "Start-Sleep 60")).build();
        var subscription = tool.callAsync(call).subscribe();
        ProcessHandle child = null;
        try {
            Path pidFile = tempDir.resolve("pid");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(pidFile) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(Files.exists(pidFile), "Command did not publish its PID");
            long pid = Long.parseLong(Files.readString(pidFile).trim());
            child = ProcessHandle.of(pid).orElseThrow();
            assertTrue(child.isAlive());

            subscription.dispose();

            child.onExit().get(10, TimeUnit.SECONDS);
            assertFalse(child.isAlive());
        } finally {
            subscription.dispose();
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void cancelledColdStartWaiterDoesNotLaunchACommand() throws Exception {
        Path fake = posixScript("fake-pwsh", "echo started >> starts");
        var probing = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var probes = new AtomicInteger();
        var tool =
                new PowerShellTool(
                        tempDir,
                        null,
                        null,
                        candidate -> {
                            probes.incrementAndGet();
                            probing.countDown();
                            return releaseProbe.await(15, TimeUnit.SECONDS);
                        }) {
                    @Override
                    String resolveExecutable() throws IOException, InterruptedException {
                        if (probing.getCount() == 0) {
                            waiting.countDown();
                        }
                        try {
                            super.resolveExecutable();
                            return fake.toString();
                        } catch (InterruptedException e) {
                            interrupted.countDown();
                            throw e;
                        }
                    }
                };
        var call = ToolCallParam.builder().input(Map.of("command", "Get-Date")).build();
        var owner = tool.callAsync(call).toFuture();
        try {
            assertTrue(probing.await(5, TimeUnit.SECONDS));
            var waiter = tool.callAsync(call).subscribe();
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
            } finally {
                waiter.dispose();
            }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS), "Waiter must not await the probe");
        } finally {
            releaseProbe.countDown();
        }
        assertEquals(ToolResultState.SUCCESS, owner.get(5, TimeUnit.SECONDS).getState());
        assertEquals(1, probes.get());
        assertEquals(List.of("started"), Files.readAllLines(tempDir.resolve("starts")));
    }

    @Test
    void interruptionBetweenResolutionAndLaunchDoesNotStartProcess() {
        var tool =
                new PowerShellTool(tempDir, "missing-executable") {
                    @Override
                    String resolveExecutable() throws IOException, InterruptedException {
                        String resolved = super.resolveExecutable();
                        Thread.currentThread().interrupt();
                        return resolved;
                    }
                };
        var result = call(tool, Map.of("command", "Get-Date"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "Command failed: Get-Date\nError: Command execution was interrupted", text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void maxOutputCharsTruncatesOutput() throws IOException {
        Path fake = posixScript("fake-pwsh", "printf 'abcdef'");
        PowerShellTool tool = new PowerShellTool(tempDir, fake.toString(), 3);

        ToolResultBlock result = call(tool, Map.of("command", "Write-Output 'abcdef'"));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(
                "[Output truncated: showing the first 3 of 6 characters. To see the rest, write the"
                        + " output to a file and read the part you need.]\nabc",
                text(result));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void drainsBothPipesPastCaptureLimitEvenWithoutCharacterLimit() throws IOException {
        Path fake =
                posixScript(
                        "fake-pwsh",
                        "printf out; dd if=/dev/zero bs=1024 count=2048 2>/dev/null\n"
                            + "printf err >&2; dd if=/dev/zero bs=1024 count=2048 >&2 2>/dev/null");
        ToolResultBlock result =
                call(
                        new PowerShellTool(tempDir, fake.toString(), null),
                        Map.of("command", "Get-Date", "timeout", 10000));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        String headers = "[stdout truncated at 1 MiB]\n[stderr truncated at 1 MiB]\n";
        int limit = 1024 * 1024;
        assertTrue(text(result).startsWith(headers + "out"));
        assertTrue(text(result).startsWith("\nerr", headers.length() + limit));
        assertEquals(headers.length() + limit * 2 + 1, text(result).length());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void timeoutPreservesBothPrefixes() throws IOException {
        Path fake = posixScript("fake-pwsh", "printf first; printf second >&2; exec sleep 10");
        ToolResultBlock result =
                call(
                        new PowerShellTool(tempDir, fake.toString()),
                        Map.of("command", "Get-Date", "timeout", 500));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "Command timed out after 500ms: Get-Date\n\nStdout:\nfirst\nStderr:\nsecond",
                text(result));
    }

    @Test
    void failedDrainRetainsBytesAndReportsFailure() throws Exception {
        InputStream closed = InputStream.nullInputStream();
        closed.close();
        PowerShellTool.PipeReader reader = prefixedReader(closed);
        FutureTask<Void> task = new FutureTask<>(reader::drain);
        task.run();

        var result = reader.snapshot(task, System.nanoTime());
        assertArrayEquals(new byte[] {'p'}, result.bytes());
        assertEquals("read failed", result.failure());

        var complete = new PowerShellTool.CapturedPipe(new byte[] {'o'}, false, null);
        var exited = new PowerShellTool.ProcessResult(0, complete, result, false);
        ToolResultBlock formatted = new PowerShellTool().formatResult(exited, "Get-Date", 1000);
        assertEquals(ToolResultState.ERROR, formatted.getState());
        assertEquals(
                "[Incomplete stderr: read failed]\n"
                        + "Command failed: Get-Date\n\nStdout:\no\nStderr:\np",
                text(formatted));
    }

    private static PowerShellTool.PipeReader prefixedReader(InputStream remaining) {
        return new PowerShellTool.PipeReader(
                new SequenceInputStream(new ByteArrayInputStream(new byte[] {'p'}), remaining));
    }

    @Test
    void expiredDrainDeadlineReturnsAlreadyCapturedBytes() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InputStream stream =
                new InputStream() {
                    @Override
                    public int read() {
                        waiting.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return -1;
                    }
                };
        PowerShellTool.PipeReader reader = prefixedReader(stream);
        FutureTask<Void> task = new FutureTask<>(reader::drain);
        Thread worker = new Thread(task);
        worker.start();
        try {
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            var result = reader.snapshot(task, System.nanoTime());
            assertEquals("drain timed out", result.failure());
            assertArrayEquals(new byte[] {'p'}, result.bytes());
        } finally {
            release.countDown();
            worker.join(5000);
        }
    }

    @Test
    void missingConfiguredExecutableReturnsFailure() {
        PowerShellTool tool =
                new PowerShellTool(tempDir, tempDir.resolve("does-not-exist").toString());

        ToolResultBlock result = call(tool, Map.of("command", "Get-Date"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(text(result).startsWith("Command failed: Get-Date\nError: "), text(result));
    }

    @Test
    void startupAndInterruptionDiagnosticsUseTheFailureBudget() {
        String command = "\uD83D\uDE00".repeat(20);
        int budget = "Command failed: ".length() + 1;
        var missing = new PowerShellTool(tempDir, tempDir.resolve("missing").toString(), budget);
        var interrupted =
                new PowerShellTool(
                        tempDir,
                        null,
                        budget,
                        candidate -> {
                            throw new InterruptedException();
                        });

        for (PowerShellTool tool : List.of(missing, interrupted)) {
            ToolResultBlock result = call(tool, Map.of("command", command));
            assertEquals(ToolResultState.ERROR, result.getState());
            assertTrue(text(result).startsWith("[Failure message truncated: showing the first 17"));
            assertEquals("Command failed: \uD83D\uDE00", text(result).split("\n", 2)[1]);
        }
    }

    @Test
    void silentTimeoutKeepsPipeNoticeOutsideTheFailureBudget() {
        var empty = new PowerShellTool.CapturedPipe(new byte[0], false, null);
        var incomplete = new PowerShellTool.CapturedPipe(new byte[0], false, "drain timed out");
        var timeout = new PowerShellTool.ProcessResult(-1, empty, incomplete, true);
        var result = new PowerShellTool(null, null, 7).formatResult(timeout, "Get-Date", 10);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "[Incomplete stderr: drain timed out]\n"
                        + "[Failure message truncated: showing the first 7 of 38 characters.]\n"
                        + "Command",
                text(result));
    }

    @Test
    void inputDiagnosticUsesTheFailureBudget() {
        var result = call(new PowerShellTool(tempDir, null, 1), Map.of());
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "[Failure message truncated: showing the first 1 of 31 characters.]\nE",
                text(result));
    }

    @Test
    void prefersPwshAndCachesResolution() throws Exception {
        List<String> probed = new ArrayList<>();
        PowerShellTool tool =
                new PowerShellTool(
                        null,
                        null,
                        30_000,
                        candidate -> {
                            probed.add(candidate);
                            return candidate.equals("pwsh");
                        });

        assertEquals("pwsh", tool.resolveExecutable());
        assertEquals("pwsh", tool.resolveExecutable());
        assertEquals(List.of("pwsh"), probed);
    }

    @Test
    void fallsBackToWindowsPowerShell() throws Exception {
        List<String> probed = new ArrayList<>();
        PowerShellTool tool =
                new PowerShellTool(
                        null,
                        null,
                        30_000,
                        candidate -> {
                            probed.add(candidate);
                            return candidate.equals("powershell.exe");
                        });

        assertEquals("powershell.exe", tool.resolveExecutable());
        assertEquals(List.of("pwsh", "powershell.exe"), probed);
    }

    @Test
    void reportsActionableErrorWhenNeitherExecutableExists() {
        PowerShellTool tool = new PowerShellTool(null, null, 30_000, candidate -> false);

        IOException error = assertThrows(IOException.class, tool::resolveExecutable);

        assertTrue(error.getMessage().contains("pwsh"), error.getMessage());
        assertTrue(error.getMessage().contains("powershell.exe"), error.getMessage());
        assertTrue(error.getMessage().contains("PATH"), error.getMessage());
    }

    @Test
    void configuredExecutableSkipsDetection() throws Exception {
        PowerShellTool tool =
                new PowerShellTool(
                        null,
                        " /custom/pwsh ",
                        30_000,
                        candidate -> {
                            throw new AssertionError(
                                    "Detection must not run for a configured path");
                        });

        assertEquals("/custom/pwsh", tool.resolveExecutable());
    }

    @Test
    void probeReturnsFalseWhenExecutableCannotStart() throws Exception {
        assertFalse(new PowerShellTool().probeExecutable("agentscope-missing-pwsh-xyz"));
    }

    @Test
    void buildScriptMatchesUpstreamWrapper() {
        String expected =
                """
                $ProgressPreference = 'SilentlyContinue'
                $command = 'Write-Output ''hello'''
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

        assertEquals(expected, PowerShellTool.buildScript("Write-Output 'hello'"));
    }

    @Test
    void buildScriptEscapesStraightAndCurlySingleQuotes() {
        String command = "Write-Output 'it\u2019s'\nGet-Item \u2018a\u2019,\u201ab\u201b";

        String script = PowerShellTool.buildScript(command);

        assertTrue(
                script.contains(
                        "$command = 'Write-Output ''it\u2019\u2019s''\n"
                                + "Get-Item \u2018\u2018a\u2019\u2019,\u201a\u201ab\u201b\u201b'"),
                script);
        assertFalse(script.contains("__COMMAND__"));
        assertTrue(script.contains("$ProgressPreference = 'SilentlyContinue'"));
        assertTrue(script.contains("[RunspaceFactory]::CreateRunspace($Host)"));
        assertTrue(script.contains("$pipeline.Commands[0].MergeMyResults('Error', 'Output')"));
        assertTrue(script.contains("$pipeline.Commands.Add('Out-Default')"));
        assertTrue(script.contains("if (-not $session.GetVariable('?')) {"));
    }

    @Test
    void encodeCommandIsUtf16LeBase64() {
        String command = "Write-Output '你好 😀'";

        String encoded = PowerShellTool.encodeCommand(command);

        assertFalse(encoded.contains("\n"));
        byte[] scriptBytes = Base64.getDecoder().decode(encoded);
        assertArrayEquals(
                PowerShellTool.buildScript(command).getBytes(StandardCharsets.UTF_16LE),
                scriptBytes);
        assertEquals(
                PowerShellTool.buildScript(command),
                new String(scriptBytes, StandardCharsets.UTF_16LE));
    }

    @Test
    void truncateOutputKeepsShortTextAndCountsCodePoints() {
        assertEquals("short", PowerShellTool.truncateOutput("short", 30_000));
        assertEquals("anything", PowerShellTool.truncateOutput("anything", null));

        String text = "ab\uD83D\uDE00cd";
        assertEquals(
                "[Output truncated: showing the first 3 of 5 characters. To see the rest, write the"
                        + " output to a file and read the part you need.]\n"
                        + "ab\uD83D\uDE00",
                PowerShellTool.truncateOutput(text, 3));
    }

    @Test
    void formatCommandFailureBoundsMessageWithHintOnlyWhenOutputExists() {
        assertEquals(
                "Command failed: cmd\n\nStdout:\nout\n\nStderr:\nerr\n",
                PowerShellTool.formatCommandFailure("cmd", "out\n", "err\n", 30_000));
        assertEquals(
                "Command failed: cmd\n",
                PowerShellTool.formatCommandFailure("cmd", "", "", 30_000));

        String noOutput = PowerShellTool.formatCommandFailure("x".repeat(50), "", "", 20);
        assertEquals(
                "[Failure message truncated: showing the first 20 of 67 characters.]\n"
                        + "Command failed: xxxx",
                noOutput);

        String withOutput = PowerShellTool.formatCommandFailure("cmd", "out\n", "err\n", 20);
        assertTrue(withOutput.startsWith("[Failure message truncated: showing the first 20 of "));
        assertTrue(withOutput.contains("To see the rest of the command output"));
        assertTrue(withOutput.contains("\nCommand failed: cmd\n"));
    }

    @Test
    void liveCommandRunsAndReturnsOutput() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result = call(tool, Map.of("command", "Write-Output 'hello'"));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("hello\n", text(result));
    }

    @Test
    void liveCommandDecodesClixmlErrorStream() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result = call(tool, Map.of("command", "throw 'boom'"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(text(result).contains("boom"), text(result));
        assertFalse(text(result).contains("#< CLIXML"), text(result));
        assertFalse(text(result).contains("_x000"), text(result));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsPowerShellDecodesClixmlErrorStream() throws Exception {
        assumeTrue(
                new PowerShellTool().probeExecutable("powershell.exe"),
                "powershell.exe is not available");
        PowerShellTool tool = new PowerShellTool(tempDir, "powershell.exe");

        ToolResultBlock result = call(tool, Map.of("command", "throw 'boom'"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(text(result).contains("boom"), text(result));
        assertFalse(text(result).contains("#< CLIXML"), text(result));
        assertFalse(text(result).contains("_x000"), text(result));
    }

    @Test
    void liveWriteErrorIsDecodedAndFails() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result = call(tool, Map.of("command", "Write-Error 'oops'"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(text(result).contains("oops"), text(result));
        assertFalse(text(result).contains("#< CLIXML"), text(result));
    }

    @Test
    void liveExitCodeFailsWithCommandEcho() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result = call(tool, Map.of("command", "exit 3"));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("Command failed: exit 3\n", text(result));
    }

    @Test
    void liveCommandUsesConfiguredWorkingDirectory() throws IOException {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result = call(tool, Map.of("command", "(Get-Location).Path"));

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(tempDir.toRealPath(), Path.of(text(result).trim()).toRealPath());
    }

    @Test
    void liveCommandPreservesUnicodeAndCurlyQuotes() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock unicode = call(tool, Map.of("command", "Write-Output '你好 😀'"));
        ToolResultBlock curly = call(tool, Map.of("command", "Write-Output \"it\u2019s\""));

        assertEquals(ToolResultState.SUCCESS, unicode.getState());
        assertEquals("你好 😀\n", text(unicode));
        assertEquals(ToolResultState.SUCCESS, curly.getState());
        assertEquals("it\u2019s\n", text(curly));
    }

    @Test
    void liveTimeoutIsReported() {
        assumePowerShellAvailable();
        PowerShellTool tool = new PowerShellTool(tempDir);

        ToolResultBlock result =
                call(tool, Map.of("command", "Start-Sleep -Seconds 10", "timeout", 500));

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("Command timed out after 500ms: Start-Sleep -Seconds 10", text(result));
    }
}
