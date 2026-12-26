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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.agentscope.harness.agent.filesystem.ShellSyntax;
import io.agentscope.harness.agent.filesystem.local.ShellResolver.ResolvedShell;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShellResolverTest {

    @Test
    void resolve_runsCommandsThroughConfiguredPath(@TempDir Path dir) throws IOException {
        Path shell = Files.createFile(dir.resolve("my-shell"));

        ResolvedShell resolved =
                ShellResolver.resolve(
                        shell.toString(),
                        System.getProperty("os.name"),
                        Map.of(),
                        Files::isRegularFile);

        assertEquals(shell.toString(), resolved.executable());
        assertEquals("-c", resolved.commandFlag());
        assertEquals(List.of(shell.toString(), "-c", "echo hi"), resolved.commandLine("echo hi"));
    }

    @Test
    void resolve_rejectsMissingConfiguredPath(@TempDir Path dir) {
        Path missing = dir.resolve("no-such-shell");

        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ShellResolver.resolve(
                                        missing.toString(),
                                        System.getProperty("os.name"),
                                        Map.of(),
                                        Files::isRegularFile));

        assertTrue(
                thrown.getMessage().contains(missing.toString()),
                "message should name the path, was: " + thrown.getMessage());
    }

    @Test
    void resolve_looksUpBareNameOnPosixPath(@TempDir Path dir) throws IOException {
        // A Windows temp directory carries a drive-letter colon, which a POSIX PATH would split on.
        assumeFalse(isWindowsHost(), "POSIX PATH semantics need a POSIX host path");
        Path bin = Files.createDirectory(dir.resolve("bin "));
        Path bash = Files.createFile(bin.resolve("bash"));

        ResolvedShell resolved =
                ShellResolver.resolve(
                        "bash", "Linux", Map.of("PATH", bin.toString()), Files::isRegularFile);

        assertEquals(bash.toString(), resolved.executable());
        assertEquals("-c", resolved.commandFlag());
    }

    @ParameterizedTest
    @ValueSource(strings = {" tools", "tools ", "\"tools\"", " "})
    void resolve_preservesLiteralPosixPathEntries(String directory) {
        assumeFalse(isWindowsHost(), "POSIX PATH semantics need a POSIX host path");
        Path expected = Paths.get(directory, "bash").toAbsolutePath().normalize();

        ResolvedShell resolved =
                ShellResolver.resolve("bash", "Linux", Map.of("PATH", directory), expected::equals);

        assertEquals(expected.toString(), resolved.executable());
    }

    @Test
    void resolve_appendsExeSuffixWhenLookingUpNameOnWindows(@TempDir Path dir) throws IOException {
        Path bash = Files.createFile(dir.resolve("bash.exe"));

        ResolvedShell resolved =
                ShellResolver.resolve(
                        "bash",
                        "Windows 11",
                        Map.of("PATH", dir.toString(), "ProgramFiles", "bad\0root"),
                        Files::isRegularFile);

        assertEquals(bash.toString(), resolved.executable());
        assertEquals("-c", resolved.commandFlag());
    }

    @Test
    void resolve_findsNameInGitForWindowsInstallWhenNotOnPath(@TempDir Path dir)
            throws IOException {
        Path gitSh = Files.createDirectories(dir.resolve("Git/bin")).resolve("sh.exe");
        Files.createFile(gitSh);

        ResolvedShell resolved =
                ShellResolver.resolve(
                        "sh",
                        "Windows 11",
                        Map.of("ProgramFiles", "bad\0root", "ProgramW6432", dir.toString()),
                        Files::isRegularFile);

        assertEquals(gitSh.toString(), resolved.executable());
    }

    @Test
    void resolve_matchesPathVariableRegardlessOfCase(@TempDir Path dir) throws IOException {
        // Windows reports the variable as "Path" in some environments.
        Path bash = Files.createFile(dir.resolve("bash.exe"));

        ResolvedShell resolved =
                ShellResolver.resolve(
                        "bash", "Windows 11", Map.of("Path", dir.toString()), Files::isRegularFile);

        assertEquals(bash.toString(), resolved.executable());
    }

    @Test
    void resolve_reportsNameThatIsNeitherOnPathNorInstalled() {
        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ShellResolver.resolve(
                                        "fish", "Linux", Map.of("PATH", ""), path -> false));

        assertTrue(
                thrown.getMessage().contains("fish"),
                "message should name the executable, was: " + thrown.getMessage());
    }

    @Test
    void resolve_passesCommandsToCmdExeWithSlashC(@TempDir Path dir) throws IOException {
        Path cmd = Files.createFile(dir.resolve("cmd.exe"));

        ResolvedShell resolved =
                ShellResolver.resolve(cmd.toString(), "Windows 11", Map.of(), Files::isRegularFile);

        assertEquals("/c", resolved.commandFlag());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh.exe", "powershell.exe"})
    void resolve_encodesWindowsPowerShellCommands(String name, @TempDir Path dir)
            throws IOException {
        Path powershell = Files.createFile(dir.resolve(name));

        ResolvedShell resolved =
                ShellResolver.resolve(
                        powershell.toString(), "Windows 11", Map.of(), Files::isRegularFile);

        String script =
                "param()\r\n[Console]::WriteLine(\"C:\\Program Files\\\u4e2d\uD83D\uDE00\")";
        List<String> argv = resolved.commandLine(script);

        assertEquals(5, argv.size(), argv.toString());
        assertEquals(
                List.of(powershell.toString(), "-OutputFormat", "Text", "-EncodedCommand"),
                argv.subList(0, 4));
        assertEquals(
                script,
                new String(Base64.getDecoder().decode(argv.get(4)), StandardCharsets.UTF_16LE));
    }

    @Test
    void resolve_treatsPreviewPowerShellAsPowerShell(@TempDir Path dir) {
        // The predicate stands in for the installed file; only the name selects the family here.
        ResolvedShell resolved =
                ShellResolver.resolve(
                        "pwsh-preview.exe",
                        "Windows 11",
                        Map.of("PATH", dir.toString()),
                        path -> true);

        assertEquals(ShellSyntax.POWERSHELL, resolved.syntax());
        assertEquals("-EncodedCommand", resolved.commandFlag());
    }

    @Test
    void windowsPathOverridesUseTheHostComparisonRule(@TempDir Path dir) throws IOException {
        Path executable = Files.createFile(dir.resolve("bash.exe"));
        var environment =
                LocalFilesystemWithShell.mergeEnvironment(
                        Map.of("PATH", "unused"), Map.of("Path", dir.toString()), true);
        assertEquals(1, environment.size());
        assertEquals(
                executable.toString(),
                ShellResolver.resolve("bash", "Windows 11", environment, Files::isRegularFile)
                        .executable());
        assertFalse(ShellResolver.isWindows("Darwin"));
    }

    @Test
    void resolve_keepsCmdExeAsWindowsDefault() {
        // Switching the default would run every existing cmd command under a POSIX shell, so the
        // default stays the shell the host itself provides.
        ResolvedShell resolved = ShellResolver.resolve(null, "Windows 11", Map.of(), path -> false);

        assertEquals("cmd.exe", resolved.executable());
        assertEquals("/c", resolved.commandFlag());
    }

    @Test
    void resolve_usesShOnPosixHosts() {
        ResolvedShell resolved = ShellResolver.resolve(null, "Linux", Map.of(), path -> false);

        assertEquals("sh", resolved.executable());
        assertEquals("-c", resolved.commandFlag());
    }

    @Test
    void resolve_makesRelativeConfiguredPathAbsolute() {
        // ProcessBuilder resolves a relative program against the child's cwd, not the JVM's.
        ResolvedShell resolved =
                ShellResolver.resolve("tools/agentscope-test-shell", "Linux", Map.of(), p -> true);

        Path expected = Paths.get("tools/agentscope-test-shell").toAbsolutePath().normalize();
        assertTrue(expected.isAbsolute(), "test premise: a relative path becomes absolute");
        assertEquals(expected.toString(), resolved.executable());
    }

    @Test
    void resolve_rejectsConfiguredDirectory(@TempDir Path dir) {
        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ShellResolver.resolve(
                                        dir.toString(),
                                        System.getProperty("os.name"),
                                        Map.of(),
                                        Files::isRegularFile));

        assertTrue(
                thrown.getMessage().contains("directory"),
                "message should say it is a directory, was: " + thrown.getMessage());
    }

    @Test
    void resolve_rejectsConfiguredFileThatIsNotExecutable(@TempDir Path dir) throws IOException {
        // Windows has no executable bit, so there is nothing for this to assert there.
        assumeFalse(isWindowsHost(), "only POSIX has an executable bit to check");
        Path notExecutable = Files.createFile(dir.resolve("notes"));
        Files.setPosixFilePermissions(notExecutable, PosixFilePermissions.fromString("rw-r--r--"));

        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ShellResolver.resolve(notExecutable.toString(), Map.of()));

        assertTrue(
                thrown.getMessage().contains("not executable"),
                "message should say it is not executable, was: " + thrown.getMessage());
    }

    @Test
    void isRunnable_acceptsAnExecutableFile(@TempDir Path dir) throws IOException {
        Path shell = Files.createFile(dir.resolve("shell"));
        if (!isWindowsHost()) {
            // Windows has no executable bit, so a created file is already runnable there.
            Files.setPosixFilePermissions(shell, PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        assertTrue(ShellResolver.isRunnable(shell));
    }

    @Test
    void isRunnable_rejectsDirectories(@TempDir Path dir) {
        // A directory carries the executable bit on POSIX, so this must exclude it explicitly.
        assertFalse(ShellResolver.isRunnable(dir));
    }

    @Test
    void isRunnable_rejectsMissingPaths(@TempDir Path dir) {
        assertFalse(ShellResolver.isRunnable(dir.resolve("absent")));
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }
}
