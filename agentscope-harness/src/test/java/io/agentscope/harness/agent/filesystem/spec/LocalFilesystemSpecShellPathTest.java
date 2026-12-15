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
package io.agentscope.harness.agent.filesystem.spec;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.ShellSyntax;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LocalFilesystemSpecShellPathTest {

    @Test
    void shellPath_isUnsetByDefault() {
        assertNull(new LocalFilesystemSpec().getShellPath());
    }

    @Test
    void shellPath_treatsBlankAsUnset() {
        assertNull(new LocalFilesystemSpec().shellPath("   ").getShellPath());
        assertNull(new LocalFilesystemSpec().shellPath(null).getShellPath());
    }

    @Test
    void shellPath_trimsTheConfiguredValue() {
        assertEquals("bash", new LocalFilesystemSpec().shellPath(" bash ").getShellPath());
    }

    @ParameterizedTest
    @CsvSource({"PATH,false", "Path,false", "PATH,true", "Path,true"})
    void windowsSettersUseLastPathForShellLookup(
            String last, boolean inheritEnv, @TempDir Path workspace) throws IOException {
        Path bin = Files.createDirectory(workspace.resolve("bin"));
        Path executable = Files.createFile(bin.resolve("cmd.exe"));
        assertTrue(executable.toFile().setExecutable(true));
        String osName = System.getProperty("os.name");
        try {
            System.setProperty("os.name", "Windows 11");
            String first = last.equals("Path") ? "PATH" : "Path";
            var spec =
                    new LocalFilesystemSpec()
                            .project(workspace)
                            .inheritEnv(inheritEnv)
                            .shellPath("cmd")
                            .env(last, "unused")
                            .env(first, workspace.toString())
                            .env(last, bin.toString());

            assertNotNull(spec.toFilesystem(workspace, null));
        } finally {
            System.setProperty("os.name", osName);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsShellAndChildUseLastExplicitPath(@TempDir Path workspace) {
        String bin = Path.of(System.getenv("ComSpec")).getParent().toString();
        for (String last : new String[] {"PATH", "Path"}) {
            String first = last.equals("Path") ? "PATH" : "Path";
            var spec =
                    new LocalFilesystemSpec()
                            .project(workspace)
                            .shellPath("cmd")
                            .env(last, "unused")
                            .env(first, workspace.toString())
                            .env(last, bin);
            var fs = (AbstractSandboxFilesystem) spec.toFilesystem(workspace, null);
            var result = fs.execute(null, "echo %PATH%", 10);
            assertEquals(0, result.exitCode(), result.output());
            assertEquals(bin, result.output().strip());
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void posixShellAndChildKeepPathCaseDistinct(@TempDir Path workspace) {
        var spec =
                new LocalFilesystemSpec()
                        .project(workspace)
                        .shellPath("sh")
                        .env("PATH", "/bin")
                        .env("Path", "other");
        var fs = (AbstractSandboxFilesystem) spec.toFilesystem(workspace, null);
        var result = fs.execute(null, "printf '%s:%s' \"$PATH\" \"$Path\"", 10);
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("/bin:other", result.output());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ":/bin", "/bin:", "/absent::/bin", ":"})
    @DisabledOnOs(OS.WINDOWS)
    void posixEmptyPathComponentFindsShellInJvmDirectory(String path, @TempDir Path workspace)
            throws IOException {
        Path runner =
                Files.createTempFile(Path.of("").toAbsolutePath(), "agentscope-path-shell-", "");
        try {
            Files.writeString(runner, "#!/bin/sh\nexec /bin/sh \"$@\"\n");
            assertTrue(runner.toFile().setExecutable(true));
            var spec =
                    new LocalFilesystemSpec()
                            .project(workspace)
                            .shellPath(runner.getFileName().toString())
                            .env("PATH", path);

            var fs =
                    assertDoesNotThrow(
                            () -> (AbstractSandboxFilesystem) spec.toFilesystem(workspace, null));
            var result = fs.execute(null, "printf '%s:%s' \"$PATH\" \"$(pwd -P)\"", 10);

            assertEquals(0, result.exitCode(), result.output());
            assertEquals(path + ":" + workspace.toRealPath(), result.output());
        } finally {
            Files.deleteIfExists(runner);
        }
    }

    @Test
    void toFilesystem_rejectsShellThatCannotBeFound(@TempDir Path workspace) {
        LocalFilesystemSpec spec =
                new LocalFilesystemSpec().project(workspace).shellPath("no-such-shell-agentscope");

        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class, () -> spec.toFilesystem(workspace, null));

        assertTrue(
                thrown.getMessage().contains("no-such-shell"),
                "message should name the executable, was: " + thrown.getMessage());
    }

    @ParameterizedTest(name = "via PATH: {0}")
    @ValueSource(booleans = {false, true})
    @DisabledOnOs(OS.WINDOWS)
    void posixShellTreatsBackslashAsPartOfExecutableName(boolean viaPath, @TempDir Path workspace)
            throws IOException {
        Path bin = Files.createDirectory(workspace.resolve("bin"));
        String name = "runner\\pwsh";
        Path runner = Files.writeString(bin.resolve(name), "#!/bin/sh\nexec /bin/sh \"$@\"\n");
        assertTrue(runner.toFile().setExecutable(true));
        var spec =
                new LocalFilesystemSpec()
                        .project(workspace)
                        .shellPath(viaPath ? name : runner.toString())
                        .env("PATH", bin.toString());

        var fs =
                assertDoesNotThrow(
                        () -> (AbstractSandboxFilesystem) spec.toFilesystem(workspace, null));
        var result = fs.execute(null, "printf '%s' posix-shell", 10);

        assertEquals(0, result.exitCode(), result.output());
        assertEquals("posix-shell", result.output());
        assertEquals(ShellSyntax.POSIX, fs.shellSyntax());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisabledOnOs(OS.WINDOWS)
    void posixShellFollowsSymlinkBeforeParentTraversal(boolean viaPath, @TempDir Path dir)
            throws IOException {
        Path project = Files.createDirectory(dir.resolve("project")).toRealPath();
        Path nested = Files.createDirectories(dir.resolve("target/nested"));
        Files.createSymbolicLink(dir.resolve("link"), nested);
        String name = "pwsh-fixture";
        Path runner =
                Files.writeString(
                        nested.getParent().resolve("runner"),
                        "#!/bin/sh\n"
                                + "printf 'selected:%s:%s:%s' \"${0##*/}\" \"$1\" \"$(pwd -P)\"\n");
        assertTrue(runner.toFile().setExecutable(true));
        Files.createSymbolicLink(nested.getParent().resolve(name), runner);
        Path decoy = Files.writeString(dir.resolve(name), "#!/bin/sh\nprintf 'decoy'\n");
        assertTrue(decoy.toFile().setExecutable(true));

        Path relativeLookup =
                Path.of("").toAbsolutePath().relativize(dir.toRealPath()).resolve("link/..");
        var spec = new LocalFilesystemSpec().project(project);
        if (viaPath) {
            spec.shellPath(name).env("PATH", relativeLookup.toString());
        } else {
            spec.shellPath(relativeLookup.resolve(name).toString());
        }

        var fs = (AbstractSandboxFilesystem) spec.toFilesystem(dir, null);
        var result = fs.execute(null, "unused", 10);
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("selected:" + name + ":-Command:" + project, result.output());
        assertEquals(ShellSyntax.POWERSHELL, fs.shellSyntax());
    }
}
