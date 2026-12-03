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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class BaseSandboxFilesystemTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    /**
     * The response {@code SandboxBackedFilesystem.execute} produces when the sandbox backend
     * call itself fails (e.g. HTTP 504): the command never ran.
     */
    private static ExecuteResponse sandboxRequestFailed() {
        return new ExecuteResponse(
                "Internal sandbox error: Execute failed (status=504)", -1, false);
    }

    // ================================================================
    // Unit tests — canned responses, run on all platforms
    // ================================================================

    @Nested
    class CannedResponseTests {

        @Test
        void writeClaimsPathExclusivelyBeforeUpload() {
            SuccessfulWriteFilesystem filesystem = new SuccessfulWriteFilesystem();

            WriteResult result = filesystem.write(RT, "/workspace/claim", "owner");

            assertTrue(result.isSuccess());
            assertEquals("owner", filesystem.uploadedContent);
        }

        @Test
        void writeFailsWhenExclusiveClaimAlreadyExists() {
            FixedResponseFilesystem filesystem =
                    new FixedResponseFilesystem(new ExecuteResponse("EXISTS", 1, false));

            WriteResult result = filesystem.write(RT, "/workspace/claim", "owner");

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("already exists"));
        }

        @Test
        void writeDoesNotTreatCommandErrorPathContainingExistsAsCollision() {
            FixedResponseFilesystem filesystem =
                    new FixedResponseFilesystem(
                            new ExecuteResponse(
                                    "mkdir: cannot create directory '/tmp/EXISTS-parent':"
                                            + " Permission denied",
                                    1,
                                    false));

            WriteResult result = filesystem.write(RT, "/tmp/EXISTS-parent/claim", "owner");

            assertFalse(result.isSuccess());
            assertFalse(result.error().contains("already exists"));
        }

        @Test
        void writePreservesCreateFailureDiagnostic() {
            FixedResponseFilesystem filesystem =
                    new FixedResponseFilesystem(
                            new ExecuteResponse("CREATE_FAILED: permission denied", 1, false));

            WriteResult result = filesystem.write(RT, "/workspace/claim", "owner");

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("permission denied"));
        }

        @Test
        void emptyWriteDoesNotAssumeUnknownCreateOutcomeSucceeded() {
            FixedResponseFilesystem filesystem =
                    new FixedResponseFilesystem(new ExecuteResponse("unknown state", null, false));

            WriteResult result = filesystem.write(RT, "/workspace/claim", "");

            assertFalse(result.isSuccess());
            assertFalse(result.isAlreadyExists());
        }

        @Test
        void writeReportsPlaceholderCleanupFailureAlongsideUploadFailure() {
            FailedUploadCleanupFilesystem filesystem = new FailedUploadCleanupFilesystem();

            WriteResult result = filesystem.write(RT, "/workspace/claim", "owner");

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("upload denied"));
            assertTrue(result.error().contains("cleanup denied"));
        }

        @Test
        void glob_recursivePattern_stripsDoubleStarPrefixBeforeFindName() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            GlobResult result = filesystem.glob(RT, "**/*.md", "/workspace");

            assertTrue(result.isSuccess());
            assertTrue(
                    filesystem.lastCommand.contains("stat -c"),
                    "glob should use stat for metadata");
            assertEquals(
                    List.of("/workspace/README.md", "/workspace/docs/guide.md"),
                    result.matches().stream().map(FileInfo::path).collect(Collectors.toList()));
        }

        @Test
        void glob_parsesSize() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            GlobResult result = filesystem.glob(RT, "*.md", "/workspace");

            assertTrue(result.isSuccess());
            assertEquals(
                    1024L,
                    result.matches().stream()
                            .filter(f -> f.path().equals("/workspace/README.md"))
                            .findFirst()
                            .orElseThrow()
                            .size());
        }

        @Test
        void glob_parsesModifiedAt() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            GlobResult result = filesystem.glob(RT, "*.md", "/workspace");

            assertTrue(result.isSuccess());
            String modifiedAt =
                    result.matches().stream()
                            .filter(f -> f.path().equals("/workspace/README.md"))
                            .findFirst()
                            .orElseThrow()
                            .modifiedAt();
            assertFalse(modifiedAt.isEmpty(), "modifiedAt should be populated");
        }

        @Test
        void ls_reportsFileSizeAndModifiedAt() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            LsResult result = filesystem.ls(RT, "/workspace");

            assertTrue(result.isSuccess());
            assertFalse(result.entries().isEmpty());

            FileInfo file =
                    result.entries().stream()
                            .filter(e -> e.path().equals("/workspace/readme.txt"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(12L, file.size());
            assertFalse(file.modifiedAt().isEmpty(), "file modifiedAt should be populated");
        }

        @Test
        void ls_reportsDirModifiedAt() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            LsResult result = filesystem.ls(RT, "/workspace");

            assertTrue(result.isSuccess());
            FileInfo dir =
                    result.entries().stream()
                            .filter(e -> e.path().equals("/workspace/docs"))
                            .findFirst()
                            .orElseThrow();
            assertTrue(dir.isDirectory());
            assertFalse(dir.modifiedAt().isEmpty(), "dir modifiedAt should be populated");
        }

        // ==================== Bug reproduction: execute failures masked as results (#2961)
        // ====================

        @Test
        void ls_executeFailure_negativeExit_shouldFailWithCause() {
            LsResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed()).ls(RT, "/workspace");

            assertFalse(result.isSuccess(), "ls should fail when the command never ran");
            assertTrue(result.error().contains("/workspace"), "error should locate the target");
            assertTrue(result.error().contains("status=504"), "error should carry the cause");
        }

        @Test
        void ls_executeFailure_nullOutput_shouldFailWithExitCodeFallback() {
            LsResult result =
                    new FixedResponseFilesystem(new ExecuteResponse(null, -1, false))
                            .ls(RT, "/workspace");

            assertFalse(result.isSuccess(), "a null-output failure must not collapse into success");
            assertTrue(
                    result.error().contains("exit code -1"),
                    "error should fall back to the exit code when no diagnostic output exists");
        }

        @Test
        void ls_executeFailure_unknownExitCode_shouldFail() {
            LsResult result =
                    new FixedResponseFilesystem(new ExecuteResponse("unknown state", null, false))
                            .ls(RT, "/workspace");

            assertFalse(result.isSuccess(), "ls should fail when the exit code is unknown");
        }

        @Test
        void ls_executeFailure_timeout_shouldFailWithMessage() {
            LsResult result =
                    new FixedResponseFilesystem(
                                    new ExecuteResponse("Command timed out after 30s", 124, false))
                            .ls(RT, "/workspace");

            assertFalse(result.isSuccess(), "ls should fail when execution times out");
            assertTrue(result.error().contains("timed out"), "error should carry the cause");
        }

        @Test
        void ls_commandFailure_positiveExit_shouldFailWithOutput() {
            LsResult result =
                    new FixedResponseFilesystem(
                                    new ExecuteResponse("sh: stat: not found", 127, false))
                            .ls(RT, "/workspace");

            assertFalse(result.isSuccess(), "ls should fail when the command itself fails");
            assertTrue(result.error().contains("stat"), "error should carry the command output");
        }

        @Test
        void read_text_executeFailure_shouldFailInsteadOfErrorAsContent() {
            ReadResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed())
                            .read(RT, "/workspace/notes.txt", 0, 10);

            assertFalse(result.isSuccess(), "read should fail when the command never ran");
            assertTrue(result.error().contains("status=504"), "error should carry the cause");
        }

        @Test
        void read_binary_executeFailure_shouldFailInsteadOfFileNotFound() {
            ReadResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed())
                            .read(RT, "/workspace/logo.png", 0, 10);

            assertFalse(result.isSuccess(), "read should fail when the command never ran");
            assertTrue(
                    result.error().contains("status=504"),
                    "execution failure must not be mislabeled as file_not_found");
        }

        @Test
        void read_binary_commandFailure_shouldKeepFileNotFoundSignal() {
            ReadResult result =
                    new FixedResponseFilesystem(new ExecuteResponse("", 1, false))
                            .read(RT, "/workspace/logo.png", 0, 10);

            assertFalse(result.isSuccess(), "a missing file is still a failure");
            assertTrue(
                    result.error().contains("file_not_found"),
                    "a real command failure keeps the designed signal");
        }

        @Test
        void read_binary_timeout_shouldFailWithMessageInsteadOfFileNotFound() {
            ReadResult result =
                    new FixedResponseFilesystem(
                                    new ExecuteResponse("Command timed out after 30s", 124, false))
                            .read(RT, "/workspace/logo.png", 0, 10);

            assertFalse(result.isSuccess(), "read should fail when execution times out");
            assertTrue(
                    result.error().contains("timed out"),
                    "a timeout must not be mislabeled as file_not_found");
        }

        @Test
        void read_binary_wrappedBase64Output_strippedToSingleLinePayload() {
            // POSIX base64 wraps output at 76 columns with \n separators; the payload surfaced
            // through FileData must be single-line so the strict Base64 decoder accepts it and
            // it matches what the local/remote backends emit (#3966).
            byte[] binary = new byte[80];
            for (int i = 0; i < binary.length; i++) {
                binary[i] = (byte) (i + 1);
            }
            String wrapped =
                    java.util.Base64.getMimeEncoder(76, "\n".getBytes()).encodeToString(binary);
            assertTrue(wrapped.contains("\n"), "fixture must actually wrap to exercise the bug");

            ReadResult result =
                    new FixedResponseFilesystem(new ExecuteResponse(wrapped + "\n", 0, false))
                            .read(RT, "/workspace/logo.png", 0, 10);

            assertTrue(result.isSuccess());
            String content = result.fileData().content();
            assertFalse(content.contains("\n"), "payload must be single-line");
            assertArrayEquals(
                    binary,
                    java.util.Base64.getDecoder().decode(content),
                    "payload must round-trip through the strict decoder");
        }

        @Test
        void read_binary_nullOutput_yieldsAnEmptyPayload() {
            ReadResult result =
                    new FixedResponseFilesystem(new ExecuteResponse(null, 0, false))
                            .read(RT, "/workspace/logo.png", 0, 10);

            assertTrue(result.isSuccess(), "a sandbox answering without output is still a read");
            assertEquals("", result.fileData().content(), "the payload falls back to empty");
        }

        @Test
        void grep_executeFailure_shouldFailInsteadOfEmptySuccess() {
            GrepResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed())
                            .grep(RT, "pattern", "/workspace", null);

            assertFalse(result.isSuccess(), "grep should fail when the command never ran");
            assertTrue(result.error().contains("status=504"), "error should carry the cause");
        }

        @Test
        void glob_executeFailure_shouldFailInsteadOfErrorAsPaths() {
            GlobResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed())
                            .glob(RT, "*.md", "/workspace");

            assertFalse(result.isSuccess(), "glob should fail when the command never ran");
            assertTrue(result.error().contains("status=504"), "error should carry the cause");
        }

        // ==================== Bug reproduction: edit python program collapsed into one line
        // (#2571) ====================

        @Test
        void edit_generatedPythonProgram_isSeparatedByRealLineFeeds() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            filesystem.edit(RT, "/workspace/file.txt", "old", "new", false);

            String cmd = filesystem.lastCommand;
            assertTrue(
                    cmd.startsWith("python3 -c \""),
                    "edit should drive the replacement through a python3 -c program");
            assertTrue(
                    cmd.contains("import sys, os, base64, json\npayload"),
                    "the python3 -c program must be separated by real line feeds");
            assertFalse(
                    cmd.contains("\\n"),
                    "a literal backslash-n sequence survives POSIX double quoting unchanged"
                            + " and collapses the program into one line");
        }

        @Test
        void edit_executeFailure_shouldFailWithCause() {
            EditResult result =
                    new FixedResponseFilesystem(sandboxRequestFailed())
                            .edit(RT, "/workspace/file.txt", "old", "new", false);

            assertFalse(result.isSuccess(), "edit should fail when the command never ran");
            assertTrue(result.error().contains("status=504"), "error should carry the cause");
        }

        @Test
        void edit_executeFailure_nullOutput_shouldFailWithExitCodeFallback() {
            EditResult result =
                    new FixedResponseFilesystem(new ExecuteResponse(null, -1, false))
                            .edit(RT, "/workspace/file.txt", "old", "new", false);

            assertFalse(result.isSuccess(), "edit should fail when the command never ran");
            assertTrue(
                    result.error().contains("exit code -1"),
                    "error should fall back to the exit code when no diagnostic output exists");
        }

        @Test
        void write_checkCommand_containsNoDoubleQuotesOrSubstitution() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            fs.write(RT, "/workspace/docs/new/notes.txt", "hello");
            assertFalse(fs.lastCommand.contains("\""), fs.lastCommand);
            assertFalse(fs.lastCommand.contains("dirname"), fs.lastCommand);
        }

        @Test
        void write_newNestedPath_mkdirsParentAsSingleQuotedLiteral() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            WriteResult result = fs.write(RT, "/workspace/my docs/new file.txt", "hello");
            assertTrue(result.isSuccess(), result.error());
            assertTrue(
                    fs.lastCommand.contains("mkdir -p '/workspace/my docs' 2>&1"), fs.lastCommand);
        }

        @Test
        void write_rootLevelFile_needsNoParentMkdir() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            WriteResult result = fs.write(RT, "/notes.txt", "hello");
            assertTrue(result.isSuccess(), result.error());
            assertFalse(fs.lastCommand.contains("mkdir"), fs.lastCommand);
        }

        @Test
        void move_checkCommand_containsNoSubstitutionOrDoubleQuotes() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            fs.move(RT, "/workspace/docs/old.txt", "/workspace/docs/new/notes.txt");
            assertFalse(fs.lastCommand.contains("dirname"), fs.lastCommand);
            assertFalse(fs.lastCommand.contains("\""), fs.lastCommand);
        }

        @Test
        void move_newNestedPath_mkdirsParentAsSingleQuotedLiteral() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            WriteResult result = fs.move(RT, "/tmp/src.txt", "/workspace/my docs/new file.txt");
            assertTrue(result.isSuccess(), result.error());
            assertTrue(
                    fs.lastCommand.startsWith("mkdir -p '/workspace/my docs' 2>&1 && mv "),
                    fs.lastCommand);
        }

        @Test
        void move_rootLevelFile_needsNoParentMkdir() {
            FakeSandboxFilesystem fs = new FakeSandboxFilesystem();
            WriteResult result = fs.move(RT, "/tmp/src.txt", "/dst.txt");
            assertTrue(result.isSuccess(), result.error());
            assertTrue(fs.lastCommand.startsWith("mv "), fs.lastCommand);
        }
    }

    // ================================================================
    // Integration tests — real shell execution, Linux only
    // ================================================================

    @Nested
    @EnabledOnOs(OS.LINUX)
    class LocalShellIntegrationTests {

        @TempDir Path tmpDir;

        @Test
        void ls_returnsRealSizeAndModifiedAt() throws IOException {
            byte[] content = "hello world\n".getBytes(StandardCharsets.UTF_8);
            Files.write(tmpDir.resolve("file.txt"), content);
            Files.createDirectory(tmpDir.resolve("subdir"));

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            LsResult result = fs.ls(RT, tmpDir.toString());

            assertTrue(result.isSuccess());
            assertEquals(2, result.entries().size());

            FileInfo file =
                    result.entries().stream()
                            .filter(e -> e.path().endsWith("file.txt"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(content.length, file.size());
            assertFalse(file.modifiedAt().isEmpty());

            FileInfo dir =
                    result.entries().stream()
                            .filter(FileInfo::isDirectory)
                            .findFirst()
                            .orElseThrow();
            assertFalse(dir.modifiedAt().isEmpty());
        }

        @Test
        void glob_returnsRealSizeAndModifiedAt() throws IOException {
            Files.write(tmpDir.resolve("a.md"), "aaa".getBytes(StandardCharsets.UTF_8));
            Path sub = Files.createDirectory(tmpDir.resolve("sub"));
            Files.write(sub.resolve("b.md"), "bbbbb".getBytes(StandardCharsets.UTF_8));

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            GlobResult result = fs.glob(RT, "**/*.md", tmpDir.toString());

            assertTrue(result.isSuccess());
            assertEquals(2, result.matches().size());

            FileInfo a =
                    result.matches().stream()
                            .filter(f -> f.path().endsWith("a.md"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(3L, a.size());
            assertFalse(a.modifiedAt().isEmpty());

            FileInfo b =
                    result.matches().stream()
                            .filter(f -> f.path().endsWith("b.md"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(5L, b.size());
            assertFalse(b.modifiedAt().isEmpty());
        }

        @Test
        void glob_emptyResultWhenNoMatch() {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            GlobResult result = fs.glob(RT, "*.xyz", tmpDir.toString());
            assertTrue(result.isSuccess());
            assertTrue(result.matches().isEmpty());
        }

        // ==================== Bug reproduction: ls shell swallows errors ====================

        @Test
        void ls_nonExistentPath_shouldReturnFail() {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            LsResult r = fs.ls(RT, "/this/path/does/not/exist/at/all");
            assertFalse(r.isSuccess(), "ls on non-existent path should fail");
        }

        @Test
        void ls_filePath_shouldReturnFail() throws IOException {
            Path file = tmpDir.resolve("file.txt");
            Files.writeString(file, "content");
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            LsResult r = fs.ls(RT, file.toAbsolutePath().toString());
            assertFalse(r.isSuccess(), "ls on a file path should fail");
        }

        // ==================== Bug reproduction: edit always failed with a SyntaxError (#2571)
        // ====================

        @Test
        void edit_singleOccurrence_replacesIt() throws IOException {
            Path file = tmpDir.resolve("notes.txt");
            Files.writeString(file, "alpha\nbeta\ngamma\n");
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();

            EditResult result = fs.edit(RT, file.toString(), "beta", "BETA", false);

            assertTrue(
                    result.isSuccess(),
                    () -> "edit should succeed on a single occurrence: " + result.error());
            assertEquals("alpha\nBETA\ngamma\n", Files.readString(file));
        }

        @Test
        void edit_multipleOccurrencesWithoutReplaceAll_failsAndKeepsFileUnchanged()
                throws IOException {
            Path file = tmpDir.resolve("multi.txt");
            Files.writeString(file, "x x x\n");
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();

            EditResult result = fs.edit(RT, file.toString(), "x", "y", false);

            assertFalse(result.isSuccess(), "edit must refuse ambiguous replacement");
            assertTrue(
                    result.error().contains("multiple times"),
                    "error should point at replaceAll: " + result.error());
            assertEquals("x x x\n", Files.readString(file));
        }

        @Test
        void edit_replaceAll_replacesEveryOccurrence() throws IOException {
            Path file = tmpDir.resolve("all.txt");
            Files.writeString(file, "x x x\n");
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();

            EditResult result = fs.edit(RT, file.toString(), "x", "y", true);

            assertTrue(
                    result.isSuccess(),
                    () -> "edit with replaceAll should succeed: " + result.error());
            assertEquals(3, result.occurrences());
            assertEquals("y y y\n", Files.readString(file));
        }

        @Test
        void write_pathWithSpaces_createsParentDirsAndWritesFile() throws IOException {
            Path target = tmpDir.resolve("my docs/new file.txt");
            WriteResult result =
                    new LocalShellSandboxFilesystem().write(RT, target.toString(), "hello");
            assertTrue(result.isSuccess(), result.error());
            assertEquals("hello", Files.readString(target));
        }

        @Test
        void write_existingFile_failsWithExistsSignal() throws IOException {
            Path target = tmpDir.resolve("exists.txt");
            Files.writeString(target, "original");
            WriteResult result =
                    new LocalShellSandboxFilesystem().write(RT, target.toString(), "hello");
            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("already exists"));
            assertEquals("original", Files.readString(target), "existing file must be untouched");
        }

        @Test
        void move_pathWithSpaces_createsParentDirsAndMovesFile() throws IOException {
            Path source = tmpDir.resolve("source.txt");
            Files.writeString(source, "hello");
            Path target = tmpDir.resolve("my docs/new file.txt");
            WriteResult result =
                    new LocalShellSandboxFilesystem()
                            .move(RT, source.toString(), target.toString());
            assertTrue(result.isSuccess(), result.error());
            assertEquals("hello", Files.readString(target));
            assertFalse(Files.exists(source), "source must be moved, not copied");
        }
    }

    @Nested
    @EnabledOnOs({OS.LINUX, OS.MAC})
    class LocalShellWriteIntegrationTests {

        @TempDir Path tmpDir;

        @Test
        void writeUploadsOverExclusivePlaceholderAndRejectsSecondWrite() throws IOException {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            Path path = tmpDir.resolve("nested/claim.txt");

            WriteResult first = fs.write(RT, path.toString(), "first");
            WriteResult second = fs.write(RT, path.toString(), "second");

            assertTrue(first.isSuccess());
            assertFalse(second.isSuccess());
            assertEquals("first", Files.readString(path));
        }

        @Test
        void emptyWriteKeepsExclusivePlaceholderWithoutUploading() throws IOException {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem(true);
            Path path = tmpDir.resolve("claim.marker");

            WriteResult first = fs.write(RT, path.toString(), "");

            assertTrue(first.isSuccess());
            assertTrue(Files.exists(path));
            assertEquals(0L, Files.size(path));
            assertTrue(fs.write(RT, path.toString(), "").isAlreadyExists());
        }

        @Test
        void writeFailureForNonWritableDirectoryIsNotReportedAsAlreadyExists() throws IOException {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            Path directory = Files.createDirectory(tmpDir.resolve("read-only"));
            Files.setPosixFilePermissions(
                    directory,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
            Assumptions.assumeFalse(
                    Files.isWritable(directory),
                    "POSIX permissions are not enforced for this user");

            try {
                WriteResult result =
                        fs.write(RT, directory.resolve("new-file").toString(), "content");

                assertFalse(result.isSuccess());
                assertFalse(result.error().contains("already exists"));
            } finally {
                Files.setPosixFilePermissions(
                        directory,
                        Set.of(
                                PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE));
            }
        }
    }

    // ================================================================
    // Test helpers
    // ================================================================

    private static final class FakeSandboxFilesystem extends BaseSandboxFilesystem {

        String lastCommand;

        @Override
        public String id() {
            return "fake";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            lastCommand = command;
            if (command.startsWith("if [ ! -e ") && command.contains("stat -c")) {
                return new ExecuteResponse(
                        "DIR:/workspace/docs\t1719300000\n"
                                + "FILE:/workspace/readme.txt\t12\t1719300000\n",
                        0,
                        false);
            }
            if (command.startsWith("find ") && command.contains("while IFS=")) {
                return new ExecuteResponse(
                        "/workspace/README.md\t1024\t1719300000\n"
                                + "/workspace/docs/guide.md\t512\t1719300000\n",
                        0,
                        false);
            }
            return new ExecuteResponse("", 0, false);
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            return files.stream().map(entry -> FileUploadResponse.success(entry.getKey())).toList();
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            return List.of();
        }
    }

    private static final class SuccessfulWriteFilesystem extends BaseSandboxFilesystem {

        private String uploadedContent;

        @Override
        public String id() {
            return "successful-write";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return new ExecuteResponse("", 0, false);
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            Map.Entry<String, byte[]> file = files.get(0);
            uploadedContent = new String(file.getValue(), StandardCharsets.UTF_8);
            return List.of(FileUploadResponse.success(file.getKey()));
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            return List.of();
        }
    }

    private static final class FailedUploadCleanupFilesystem extends BaseSandboxFilesystem {

        @Override
        public String id() {
            return "failed-upload-cleanup";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return command.startsWith("mkdir -p ")
                    ? new ExecuteResponse("", 0, false)
                    : new ExecuteResponse("cleanup denied", 1, false);
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            return List.of(FileUploadResponse.fail(files.get(0).getKey(), "upload denied"));
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            return List.of();
        }
    }

    /**
     * execute() always returns the fixed response, standing in for any execution-layer outcome
     * (successful or failing) without a live sandbox.
     */
    private static final class FixedResponseFilesystem extends BaseSandboxFilesystem {

        private final ExecuteResponse response;

        FixedResponseFilesystem(ExecuteResponse response) {
            this.response = response;
        }

        @Override
        public String id() {
            return "fixed-response";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return response;
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            return List.of();
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            return List.of();
        }
    }

    private static final class LocalShellSandboxFilesystem extends BaseSandboxFilesystem {

        private final boolean failUploads;

        private LocalShellSandboxFilesystem() {
            this(false);
        }

        private LocalShellSandboxFilesystem(boolean failUploads) {
            this.failUploads = failUploads;
        }

        @Override
        public String id() {
            return "local-shell";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            try {
                Process p =
                        new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
                String output =
                        new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                int exitCode = p.waitFor();
                return new ExecuteResponse(output, exitCode, false);
            } catch (Exception e) {
                return new ExecuteResponse("execute failed: " + e.getMessage(), 1, false);
            }
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            if (failUploads) {
                return List.of(FileUploadResponse.fail(files.get(0).getKey(), "unexpected upload"));
            }
            return files.stream()
                    .map(
                            entry -> {
                                try {
                                    Path target = Path.of(entry.getKey());
                                    if (target.getParent() != null) {
                                        Files.createDirectories(target.getParent());
                                    }
                                    Files.write(target, entry.getValue());
                                    return FileUploadResponse.success(entry.getKey());
                                } catch (IOException e) {
                                    return FileUploadResponse.fail(entry.getKey(), e.getMessage());
                                }
                            })
                    .toList();
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            return List.of();
        }
    }
}
