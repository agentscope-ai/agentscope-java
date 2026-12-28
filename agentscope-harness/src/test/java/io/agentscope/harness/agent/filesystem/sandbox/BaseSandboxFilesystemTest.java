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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertText;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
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
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.tool.FilesystemTool;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class BaseSandboxFilesystemTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    /** Mirrors how {@code edit()} hands user content to the sandbox. */
    private static String base64(String value) {
        return java.util.Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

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
        void truncatedFileReadsAndSearchesMustFail() {
            var fs = new FixedResponseFilesystem(new ExecuteResponse("AQID", 0, true));
            assertAll(
                    () -> assertFalse(fs.ls(RT, "/workspace").isSuccess()),
                    () ->
                            assertTrue(
                                    fs.glob(RT, "*.txt", "/workspace")
                                            .error()
                                            .contains("truncated")),
                    () ->
                            assertTrue(
                                    fs.grep(RT, "needle", "/workspace", null)
                                            .error()
                                            .contains("truncated")),
                    () -> assertFalse(fs.read(RT, "/workspace/a.txt", 0, 10).isSuccess()),
                    () -> assertFalse(fs.read(RT, "/workspace/a.png", 0, 10).isSuccess()));
        }

        @Test
        void searchPreservesConfirmedTimeout() {
            var fs =
                    new FixedResponseFilesystem(
                            new ExecuteResponse("Command timed out", 124, false, true));

            assertTrue(fs.glob(RT, "*.txt", "/workspace").error().contains("timed out"));
            assertTrue(fs.grep(RT, "needle", "/workspace", null).error().contains("timed out"));
        }

        @Test
        void readRejectsOrdinaryContentWithoutCompletionFrame() {
            var fs = new FixedResponseFilesystem(new ExecuteResponse("first\nD\n", 0, false));

            var result = fs.read(RT, "/workspace/file.txt", 0, 10);

            assertFalse(result.isSuccess(), "ordinary D content is not proof of completion");
            assertTrue(result.error().contains("could not complete reading"));
        }

        @Test
        void readRejectsUnframedMissingAndEmptyMarkers() {
            for (String output : List.of("M\n", "E\n")) {
                var fs = new FixedResponseFilesystem(new ExecuteResponse(output, 0, false));
                var result = fs.read(RT, "/workspace/file.txt", 0, 10);

                assertFalse(result.isSuccess(), output);
                assertTrue(result.error().contains("could not complete reading"));
            }
        }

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
        void globFiles_sortsByTimeWithPathFallback() {
            var fs = new FakeSandboxFilesystem();
            fs.globOutput = "FILE:b\t2\t-\nFILE:z\t3\t200\nFILE:a\t0\tinvalid\nFILE:x\t1\t-100\n";
            var result = new FilesystemTool(fs).globFiles(RT, "*", "/");
            assertEquals(
                    "z (3 bytes)\nx (1 bytes)\na (0 bytes)\nb (2 bytes)",
                    assertText(result, ToolResultState.SUCCESS));
        }

        @Test
        void glob_rejectsIncompleteSandboxListing() {
            var fs = new FixedResponseFilesystem(new ExecuteResponse("FILE:a\t2\t100\nb", 0, true));
            var complete = new FakeSandboxFilesystem();
            for (var backend :
                    List.of(
                            fs,
                            new RoutedSandboxFilesystem(fs, Map.of("docs/", complete)),
                            new CompositeFilesystem(complete, Map.of("docs/", fs)),
                            new OverlayFilesystem(fs, complete),
                            new OverlayFilesystem(complete, fs))) {
                var result = new FilesystemTool(backend).globFiles(RT, "*", "/");
                assertTrue(assertText(result, ToolResultState.ERROR).contains("truncated"));
            }
        }

        @Test
        void globFiles_preservesModificationTimesWithCrLf() {
            var fs = new FakeSandboxFilesystem();
            fs.globOutput = "FILE:a\t2\t100\r\nFILE:z\t1\t200\r\n";
            var result = new FilesystemTool(fs).globFiles(RT, "*", "/");
            assertEquals("z (1 bytes)\na (2 bytes)", assertText(result, ToolResultState.SUCCESS));
        }

        @Test
        void edit_doesNotIncludeSandboxDiagnosticsInPreview() {
            var fs =
                    new FixedResponseFilesystem(
                            new ExecuteResponse(
                                    "__RESULT__{\"count\": 1}\n\n[stderr] warning", 0, false));
            assertEquals("", fs.edit(RT, "/f", "old", "old", false).diffHunks());
            var withDiff =
                    new FixedResponseFilesystem(
                            new ExecuteResponse(
                                    "__RESULT__{\"count\": 1}\n"
                                            + "__DIFF__\"@@ -1 +1 @@\\n"
                                            + "-old\\n"
                                            + "+new\\n"
                                            + "\"\n"
                                            + "[stderr] warning",
                                    0,
                                    false));
            assertEquals(
                    "@@ -1 +1 @@\n-old\n+new\n",
                    withDiff.edit(RT, "/f", "old", "new", false).diffHunks());
        }

        @Test
        void edit_cutOffPreviewPreservesSuccessWithoutRetrying() {
            var fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse("__RESULT__{\"count\": 1}\n__DIFF__\"@@ -1", 0, true));
            var result = fs.edit(RT, "/f", "old", "new", false);
            assertTrue(result.isSuccess());
            assertTrue(result.diffHunks().endsWith("[diff truncated]"));
            assertEquals(1, fs.executeCalls);
            assertTrue(fs.downloadedPaths.isEmpty());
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

        @Test
        void edit_native_success_encodesParamsAndRunsInlineScript() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("__RESULT__{\"count\": 1}\n", 0, false));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(result.isSuccess());
            assertEquals("/workspace/f.txt", result.path());
            assertEquals(1, result.occurrences());
            // no staging directory and no file transfer at all
            assertTrue(fs.uploadedFiles.isEmpty());
            assertTrue(fs.lastCommand.contains("python3 - "));
            assertTrue(fs.lastCommand.contains("'/workspace/f.txt'"));
            assertTrue(fs.lastCommand.contains("'" + base64("World") + "'"));
            assertTrue(fs.lastCommand.contains("'" + base64("Java") + "'"));
            assertTrue(fs.lastCommand.contains("__AGENTSCOPE_EDIT_PY__"));
            // python's exit status must reach Java (else 127 never surfaces as a fallback)
            assertTrue(
                    fs.lastCommand.contains("exit $__ec"),
                    "exit code passthrough required: " + fs.lastCommand);
        }

        // ==================== Bug reproduction: edit program collapsed into one line
        // (#2571) ====================

        @Test
        void edit_generatedPythonProgram_isSeparatedByRealLineFeeds() {
            FakeSandboxFilesystem filesystem = new FakeSandboxFilesystem();

            filesystem.edit(RT, "/workspace/file.txt", "old", "new", false);

            String cmd = filesystem.lastCommand;
            assertTrue(
                    cmd.startsWith("python3 - "),
                    "edit should drive the replacement through a python3 program");
            // The regression was a program collapsed onto one line, so the invariant is that
            // statements are separated by real line feeds. A backslash-n may still appear inside
            // the program's own string literals (the CRLF normalizer), which is harmless.
            assertTrue(
                    cmd.contains("import base64, os, sys, json, uuid\ntarget"),
                    "the python program must be separated by real line feeds");
            assertTrue(
                    cmd.contains("\ncount = text.count(old)"),
                    "every statement must be on its own line, not joined by an escape");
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
        void edit_native_writeFailedDetailWithErrorLikePath_notMisclassified() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse(
                            "__RESULT__{\"error\": \"write_failed\", \"detail\": \"[Errno 13]"
                                    + " '/ws/string_not_found/x'\"}\n",
                            0,
                            false));
            // write_failed now degrades to transfer; the path name must not be mistaken
            // for a string_not_found error, so the fallback must still run and report
            // its own (transfer) outcome.
            fs.withDownloadResult(
                    List.of(FileDownloadResponse.fail("/ws/string_not_found/x", "nope")));

            EditResult result = fs.edit(RT, "/ws/string_not_found/x", "a", "b", false);

            assertFalse(result.isSuccess());
            assertFalse(result.error().contains("String not found in file"));
            assertTrue(fs.downloadedPaths.contains("/ws/string_not_found/x"));
        }

        @Test
        void edit_native_writeFailed_fallsBackToTransfer() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse(
                            "__RESULT__{\"error\": \"write_failed\", \"detail\": \"[Errno 13]\"}\n",
                            0,
                            false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "Hello World!".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(result.isSuccess(), "write_failed should degrade: " + result.error());
            assertEquals(1, result.occurrences());
            assertTrue(fs.downloadedPaths.contains("/workspace/f.txt"));
            assertEquals(
                    "Hello Java!",
                    new String(fs.uploadedFiles.get(0).getValue(), StandardCharsets.UTF_8));
        }

        @Test
        void edit_native_multilineParams_enterCommandOnlyBase64Encoded() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("__RESULT__{\"count\": 1}\n", 0, false));
            String oldStr = "line2\"quote\\backslash\nline2b";
            String newStr = "replaced\"line\\here\nnewline";

            EditResult result = fs.edit(RT, "/workspace/f.txt", oldStr, newStr, false);

            assertTrue(result.isSuccess());
            assertTrue(
                    fs.lastCommand.contains("'" + base64(oldStr) + "'"),
                    "old should be present base64-encoded");
            assertTrue(
                    fs.lastCommand.contains("'" + base64(newStr) + "'"),
                    "new should be present base64-encoded");
            // raw multiline/quoted content must not appear: it would break the single-quoted
            // argument, and a newline would split the command into extra lines.
            assertFalse(
                    fs.lastCommand.contains(oldStr),
                    "raw user content must not leak into the command string");
            assertFalse(fs.lastCommand.contains("\n" + newStr));
        }

        @Test
        void edit_argumentsTooLarge_isRejectedWithoutExecuting() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("__RESULT__{\"count\": 1}\n", 0, false));
            // 100 KiB of text base64-encodes to ~137 KiB, past the 112 KiB command budget and
            // also past the kernel's 128 KiB single-argument limit.
            String huge = "a".repeat(100 * 1024);

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", huge, false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("too large"));
            assertTrue(result.error().contains("Split the edit"));
            assertEquals(0, fs.executeCalls, "oversized arguments must not reach the sandbox");
            assertTrue(fs.uploadedFiles.isEmpty());
        }

        @Test
        void edit_lockFailureDoesNotRetryThroughUnlockedTransfer() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse(
                            "__RESULT__{\"error\":\"lock_failed\",\"detail\":\"Operation not"
                                    + " supported\"}",
                            0,
                            false));
            EditResult result = fs.edit(RT, "/workspace/file", "old", "new", false);
            assertFalse(result.isSuccess());
            assertEquals(
                    "Error locking file '/workspace/file': Operation not supported",
                    result.error());
            assertTrue(fs.downloadedPaths.isEmpty());
            assertTrue(fs.uploadedFiles.isEmpty());
        }

        @Test
        void edit_native_stringNotFound_mapsError() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse("__RESULT__{\"error\": \"string_not_found\"}\n", 0, false));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "nonexistent", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("String not found"));
        }

        @Test
        void edit_native_multipleOccurrences_mapsCount() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse(
                            "__RESULT__{\"error\": \"multiple_occurrences\", \"count\": 3}\n",
                            0,
                            false));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "foo", "x", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("3 times"));
        }

        @Test
        void edit_transferPathReuploaded_contentAfterFallback() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "Hello World!".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(result.isSuccess(), "fallback should succeed: " + result.error());
            assertTrue(result.diffHunks().contains("-Hello World!\n"));
            assertTrue(result.diffHunks().contains("+Hello Java!\n"));
            // the fallback re-uploads exactly one file: the edited content
            assertEquals(1, fs.uploadedFiles.size());
            assertEquals(
                    "Hello Java!",
                    new String(fs.uploadedFiles.get(0).getValue(), StandardCharsets.UTF_8));
        }

        @Test
        void edit_emptyOldString_failsFast() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            EditResult result = fs.edit(RT, "/workspace/f.txt", "", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("oldString must not be null or empty"));
            assertTrue(fs.uploadedFiles.isEmpty());
        }

        @Test
        void edit_pythonMissing_fallsBackToTransfer() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "Hello World!".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(result.isSuccess(), "fallback should succeed: " + result.error());
            assertEquals(1, result.occurrences());
            assertTrue(fs.downloadedPaths.contains("/workspace/f.txt"));
            assertEquals(
                    "Hello Java!",
                    new String(fs.uploadedFiles.get(0).getValue(), StandardCharsets.UTF_8));
        }

        @Test
        void edit_pythonMissing_transferDownloadFails_reportsReadFailureNotMissingFile() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("python3: command not found", 127, false));
            fs.withDownloadResult(List.of());

            EditResult result = fs.edit(RT, "/workspace/missing.txt", "old", "new", false);

            assertFalse(result.isSuccess());
            // a failed download is not evidence that the file is absent
            assertFalse(result.error().contains("not found"));
            assertTrue(result.error().contains("Could not read file"));
        }

        @Test
        void edit_pythonMissing_transferDownloadError_carriesCause() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("python3: command not found", 127, false));
            fs.withDownloadResult(
                    List.of(FileDownloadResponse.fail("/workspace/f.txt", "permission denied")));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "old", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("Could not read file"));
            assertTrue(
                    result.error().contains("permission denied"), "underlying cause must survive");
        }

        @Test
        void edit_native_statFailure_mapsToWriteFailedNotRawTraceback() {
            // A target that vanishes between the script's read and its stat used to raise an
            // uncaught OSError, so no __RESULT__ line was printed and Java reported
            // "unexpected server response" instead of a mapped error.
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse(
                            "Traceback (most recent call last):\n  FileNotFoundError: '/gone.txt'"
                                    + "\n__RESULT__{\"error\": \"write_failed\", \"detail\":"
                                    + " \"[Errno 2] No such file or directory\"}\n",
                            0,
                            false));
            fs.withDownloadResult(
                    List.of(FileDownloadResponse.success("/gone.txt", "Hello".getBytes())));

            EditResult result = fs.edit(RT, "/gone.txt", "Hello", "Hi", false);

            // write_failed is treated as "target untouched", so the transfer path retries
            assertTrue(result.isSuccess(), "write_failed should degrade: " + result.error());
            assertEquals(1, result.occurrences());
        }

        @Test
        void edit_pythonMissing_transferStringNotFound() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "hello world".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "nonexistent", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("String not found"));
            // transfer downloaded and found no match, so nothing was re-uploaded
            assertTrue(fs.uploadedFiles.isEmpty());
        }

        @Test
        void edit_pythonMissing_transferMultipleOccurrences() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("python3: command not found", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "foo bar foo".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "foo", "x", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("appears"));
        }

        @Test
        void edit_pythonMissing_transferReplaceAll() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "a b a b a".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "a", "x", true);

            assertTrue(result.isSuccess());
            assertEquals(3, result.occurrences());
            assertEquals(
                    "x b x b x",
                    new String(fs.uploadedFiles.get(0).getValue(), StandardCharsets.UTF_8));
        }

        @Test
        void edit_pythonMissing_transferEmptyFile() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(FileDownloadResponse.success("/workspace/f.txt", new byte[0])));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "old", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("empty"));
        }

        @Test
        void edit_pythonMissing_transferUploadFails() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "hello world".getBytes())));
            fs.withTransferUploadFailure("disk full");

            EditResult result = fs.edit(RT, "/workspace/f.txt", "world", "Java", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("disk full"));
        }

        @Test
        void edit_pythonMissing_transferInvalidUtf8_failsInsteadOfReencoding() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 127, false));
            // 0xFF is never valid UTF-8 (a legacy-encoding byte); the fallback must
            // refuse rather than replace it and silently rewrite the file.
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", new byte[] {'a', (byte) 0xFF, 'b'})));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "a", "x", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("not valid UTF-8"));
            // nothing was re-uploaded
            assertTrue(fs.uploadedFiles.isEmpty());
        }

        @Test
        void edit_pythonMissing_stderrOnly_exitZero_fallsBack() {
            // Backends that report "python3: not found" on stderr while the trailing
            // shell commands keep the overall exit code at 0 (before exit passthrough,
            // or when stderr is the only signal available).
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("sh: 1: python3: not found\n", 0, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "Hello World!".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(
                    result.isSuccess(),
                    "stderr-based detection should fall back: " + result.error());
            assertEquals(1, result.occurrences());
        }

        @Test
        void edit_nullNewString_isRejected_notTreatedAsDeletion() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", null, false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("must not be null"));
            assertTrue(fs.uploadedFiles.isEmpty(), "nothing should be staged for a rejected call");
        }

        @Test
        void edit_emptyNewString_deletesWithNormalSemantics() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("__RESULT__{\"count\": 2}\n", 0, false));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "", false);

            assertTrue(result.isSuccess());
            assertEquals(2, result.occurrences());
            // an empty newString encodes to an empty argv entry: a real deletion
            assertTrue(fs.lastCommand.contains("''"));
        }

        @Test
        void edit_pythonNotExecutable_exit126_fallsBackToTransfer() {
            // 126 = python3 found but not executable; without this the call would surface as
            // "unexpected server response" instead of degrading to the transfer path.
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(
                    new ExecuteResponse("sh: 1: python3: Permission denied\n", 126, false));
            fs.withDownloadResult(
                    List.of(
                            FileDownloadResponse.success(
                                    "/workspace/f.txt", "Hello World!".getBytes())));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertTrue(result.isSuccess(), "126 should fall back: " + result.error());
            assertEquals(1, result.occurrences());
        }

        @Test
        void edit_malformedResultJson_failsWithRawPayload() {
            EditSpyFilesystem fs = new EditSpyFilesystem();
            fs.withExecuteResult(new ExecuteResponse("__RESULT__not-json{{", 0, false));

            EditResult result = fs.edit(RT, "/workspace/f.txt", "World", "Java", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("not-json{{"));
        }

        // ==================== Bug reproduction: double-quoted "$(dirname ...)" breaks docker
        // exec on Windows hosts (#3850) ====================

        @Test
        void write_checkCommand_containsNoDoubleQuotesOrSubstitution() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            fs.write(RT, "/workspace/docs/new/notes.txt", "hello");

            // The docker CLI on Windows hosts mangles arguments carrying double-quoted
            // command substitution, so the check command must avoid the construct entirely.
            assertFalse(
                    fs.lastCommand.contains("\""),
                    "double quotes break docker exec on Windows hosts: " + fs.lastCommand);
            assertFalse(
                    fs.lastCommand.contains("dirname"),
                    "command substitution must not be used for the parent dir: " + fs.lastCommand);
        }

        @Test
        void write_newNestedPath_mkdirsParentAsSingleQuotedLiteral() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            WriteResult result = fs.write(RT, "/workspace/my docs/new file.txt", "hello");

            assertTrue(result.isSuccess(), "write should succeed: " + result.error());
            assertTrue(
                    fs.lastCommand.contains("mkdir -p '/workspace/my docs' 2>&1"),
                    "parent with spaces must be created via a single-quoted literal: "
                            + fs.lastCommand);
        }

        @Test
        void write_rootLevelFile_needsNoParentMkdir() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            WriteResult result = fs.write(RT, "/notes.txt", "hello");

            assertTrue(result.isSuccess(), "write should succeed: " + result.error());
            assertFalse(
                    fs.lastCommand.contains("mkdir"),
                    "a root-level file needs no parent creation: " + fs.lastCommand);
        }

        @Test
        void move_checkCommand_containsNoSubstitutionOrDoubleQuotes() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            fs.move(RT, "/workspace/docs/old.txt", "/workspace/docs/new/notes.txt");

            assertFalse(
                    fs.lastCommand.contains("dirname"),
                    "command substitution must not be used for the parent dir: " + fs.lastCommand);
            assertFalse(
                    fs.lastCommand.contains("\""),
                    "double quotes break docker exec on Windows hosts: " + fs.lastCommand);
        }

        @Test
        void move_newNestedPath_mkdirsParentAsSingleQuotedLiteral() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            WriteResult result = fs.move(RT, "/tmp/src.txt", "/workspace/my docs/new file.txt");

            assertTrue(result.isSuccess(), "move should succeed: " + result.error());
            assertTrue(
                    fs.lastCommand.startsWith("mkdir -p '/workspace/my docs' 2>&1 && mv "),
                    "parent with spaces must be created via a single-quoted literal before mv: "
                            + fs.lastCommand);
        }

        @Test
        void move_rootLevelFile_needsNoParentMkdir() {
            EditSpyFilesystem fs = new EditSpyFilesystem();

            WriteResult result = fs.move(RT, "/tmp/src.txt", "/dst.txt");

            assertTrue(result.isSuccess(), "move should succeed: " + result.error());
            assertTrue(
                    fs.lastCommand.startsWith("mv "),
                    "a root-level target needs no parent creation: " + fs.lastCommand);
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

        @Test
        void edit_reopensTargetReplacedWhileWaitingForLock() throws Exception {
            Path target = Files.writeString(tmpDir.resolve("shared"), "one two");
            Path replacement = Files.writeString(tmpDir.resolve("new"), "1 two");
            String lock =
                    """
                    import fcntl, sys
                    with open(sys.argv[1], "r+b") as f:
                        fcntl.flock(f, fcntl.LOCK_EX)
                        print("locked", flush=True)
                        sys.stdin.read()
                    """;
            Process holder =
                    new ProcessBuilder("python3", "-c", lock, target.toString())
                            .redirectErrorStream(true)
                            .start();
            var pool = Executors.newSingleThreadExecutor();
            try {
                assertEquals("locked", holder.inputReader().readLine());
                var fs = new LocalShellSandboxFilesystem(true);
                var edit = pool.submit(() -> fs.edit(RT, target.toString(), "two", "2", false));
                assertThrows(TimeoutException.class, () -> edit.get(300, TimeUnit.MILLISECONDS));
                // Both versions match "two". Reading the old inode would silently lose "1".
                Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING);
                holder.getOutputStream().close();
                EditResult result = edit.get(5, TimeUnit.SECONDS);
                assertTrue(result.isSuccess(), result.error());
                assertEquals("1 2", Files.readString(target));
            } finally {
                holder.destroyForcibly();
                pool.shutdownNow();
            }
        }

        @Test
        void edit_simpleReplacement() throws IOException {
            Path file = tmpDir.resolve("test.txt");
            Files.writeString(file, "Hello World");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "edit should succeed: " + result.error());
            assertEquals("Hello Java", Files.readString(file));
            assertEquals(1, result.occurrences());
        }

        @Test
        void edit_withSpecialCharacters() throws IOException {
            Path file = tmpDir.resolve("special.txt");
            Files.writeString(file, "line1\nline2\"quote\\backslash\nline3");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result =
                    fs.edit(
                            RT,
                            file.toString(),
                            "line2\"quote\\backslash",
                            "replaced\"line\\here",
                            false);

            assertTrue(result.isSuccess(), "edit should succeed: " + result.error());
            assertEquals("line1\nreplaced\"line\\here\nline3", Files.readString(file));
            assertEquals(1, result.occurrences());
        }

        @Test
        void edit_replaceAll() throws IOException {
            Path file = tmpDir.resolve("replace.txt");
            Files.writeString(file, "a b a b a");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "a", "x", true);

            assertTrue(result.isSuccess(), "edit should succeed: " + result.error());
            assertEquals("x b x b x", Files.readString(file));
            assertEquals(3, result.occurrences());
        }

        @Test
        void edit_fileNotFound() {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result =
                    fs.edit(RT, tmpDir.resolve("nonexistent.txt").toString(), "old", "new", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("not found"));
        }

        @Test
        void edit_stringNotFound() throws IOException {
            Path file = tmpDir.resolve("missing.txt");
            Files.writeString(file, "Hello World");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "Goodbye", "Hi", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("String not found"));
        }

        @Test
        void edit_multipleOccurrencesWithoutReplaceAll() throws IOException {
            Path file = tmpDir.resolve("multi.txt");
            Files.writeString(file, "foo bar foo baz foo");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "foo", "x", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("appears"));
            // an ambiguous replacement must leave the file untouched
            assertEquals("foo bar foo baz foo", Files.readString(file));
        }

        @Test
        void edit_pathContainingHeredocDelimiter_doesNotTruncateCommand() throws IOException {
            // A newline inside the single-quoted target argument stays part of the argument: it
            // does not terminate the command line, and the heredoc body is only read afterwards.
            // So a path whose own line equals the delimiter cannot close the heredoc early.
            Path dir = Files.createDirectory(tmpDir.resolve("dir__AGENTSCOPE_EDIT_PY__"));
            Path file = dir.resolve("f.txt");
            Files.writeString(file, "Hello World");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "World", "Java", false);

            assertTrue(
                    result.isSuccess(),
                    "delimiter-shaped path should still edit: " + result.error());
            assertEquals("Hello Java", Files.readString(file));
        }

        // ==================== heredoc quoting edges — the file path is the last piece of
        // user input that still passes through shell quoting ====================

        @Test
        void edit_pathContainingSingleQuote_editsTheRightFile() throws IOException {
            Path file = tmpDir.resolve("it's a file.txt");
            Files.writeString(file, "Hello World");
            // A sibling whose name is one substitution away: if quoting broke, the edit could
            // land here instead.
            Path decoy = tmpDir.resolve("its a file.txt");
            Files.writeString(decoy, "Hello World");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "single-quoted path should edit: " + result.error());
            assertEquals("Hello Java", Files.readString(file));
            assertEquals("Hello World", Files.readString(decoy), "decoy must be untouched");
        }

        @Test
        void edit_pathContainingBacktick_doesNotTriggerCommandSubstitution() throws IOException {
            Path file = tmpDir.resolve("`id`.txt");
            Files.writeString(file, "Hello World");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "backtick path should edit: " + result.error());
            assertEquals("Hello Java", Files.readString(file));
        }

        @Test
        void edit_paramsEndingWithNewline_surviveEncodingAndHeredoc() throws IOException {
            Path file = tmpDir.resolve("trailing.txt");
            Files.writeString(file, "keep\nreplace me\n");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            // old carries a trailing newline: a newline in a command argument would split the
            // command into extra lines, so this pins the encoding end-to-end.
            EditResult result = fs.edit(RT, file.toString(), "replace me\n", "done\n", false);

            assertTrue(
                    result.isSuccess(), "trailing-newline params should edit: " + result.error());
            assertEquals(1, result.occurrences());
            assertEquals("keep\ndone\n", Files.readString(file));
        }

        @Test
        void edit_crlfFile_matchesLfPattern() throws IOException {
            Path file = tmpDir.resolve("crlf.txt");
            Files.writeString(file, "alpha\r\nbeta\r\ngamma\r\n");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "beta", "BETA", false);

            assertTrue(result.isSuccess(), "CRLF file must match an LF pattern: " + result.error());
            assertEquals(1, result.occurrences());
            assertEquals("alpha\nBETA\ngamma\n", Files.readString(file));
        }

        @Test
        void edit_crlf_parityBetweenNativeAndFallback() throws IOException {
            // The native path and the transfer fallback must accept and reject the same edits;
            // otherwise an edit succeeds only when python3 happens to be present.
            Path nativeFile = tmpDir.resolve("crlf-native.txt");
            Files.writeString(nativeFile, "one\r\ntwo\r\n");
            EditResult nativeResult =
                    new LocalShellSandboxFilesystem()
                            .edit(RT, nativeFile.toString(), "two", "2", false);

            Path fallbackFile = tmpDir.resolve("crlf-fallback.txt");
            Files.writeString(fallbackFile, "one\r\ntwo\r\n");
            EditResult fallbackResult =
                    new LocalShellFallbackFilesystem(false)
                            .edit(RT, fallbackFile.toString(), "two", "2", false);

            assertTrue(nativeResult.isSuccess(), "native: " + nativeResult.error());
            assertTrue(fallbackResult.isSuccess(), "fallback: " + fallbackResult.error());
            assertEquals(nativeResult.occurrences(), fallbackResult.occurrences());
            assertEquals(Files.readString(nativeFile), Files.readString(fallbackFile));
        }

        @Test
        void edit_crlf_ambiguousOccurrenceStillRejected() throws IOException {
            // The >1 guard must fire on CRLF content on the native path too, matching the
            // shared replacement semantics.
            Path file = tmpDir.resolve("crlf-multi.txt");
            Files.writeString(file, "a\r\na\r\n");

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, file.toString(), "a", "x", false);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("2 times"));
            assertEquals("a\r\na\r\n", Files.readString(file), "file must be untouched");
        }

        @Test
        void edit_symlinkTarget_preservesLinkAndWritesThrough() throws IOException {
            Path real = tmpDir.resolve("real.txt");
            Files.writeString(real, "Hello World");
            Path link = tmpDir.resolve("link.txt");
            Files.createSymbolicLink(link, real.getFileName());

            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            EditResult result = fs.edit(RT, link.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "edit through link should succeed: " + result.error());
            // the link itself is still a symlink (os.replace must not replace the link)
            assertTrue(Files.isSymbolicLink(link), "symlink must survive the edit");
            // and the content landed in the real target
            assertEquals("Hello Java", Files.readString(real));
        }

        @Test
        void edit_fallback_writeThroughUploadPreservesSymlink() throws IOException {
            // Forced transfer fallback (python3 "missing"): an exec-style backend whose
            // upload opens the path (shell redirection semantics) writes through the link.
            Path real = tmpDir.resolve("real2.txt");
            Files.writeString(real, "Hello World");
            Path link = tmpDir.resolve("link2.txt");
            Files.createSymbolicLink(link, real.getFileName());

            LocalShellFallbackFilesystem fs = new LocalShellFallbackFilesystem(false);
            EditResult result = fs.edit(RT, link.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "fallback should succeed: " + result.error());
            assertEquals(1, result.occurrences());
            assertTrue(Files.isSymbolicLink(link), "write-through upload preserves the link");
            assertEquals("Hello Java", Files.readString(real));
        }

        @Test
        void edit_fallback_replacingUploadReplacesSymlink() throws IOException {
            // A backend whose upload replaces the path (temp+rename at filePath) breaks the
            // link — the documented divergence from the native path, owned by the backend.
            Path real = tmpDir.resolve("real3.txt");
            Files.writeString(real, "Hello World");
            Path link = tmpDir.resolve("link3.txt");
            Files.createSymbolicLink(link, real.getFileName());

            LocalShellFallbackFilesystem fs = new LocalShellFallbackFilesystem(true);
            EditResult result = fs.edit(RT, link.toString(), "World", "Java", false);

            assertTrue(result.isSuccess(), "fallback should succeed: " + result.error());
            assertFalse(Files.isSymbolicLink(link), "replacing upload replaces the link");
            assertEquals("Hello Java", Files.readString(link));
            assertEquals("Hello World", Files.readString(real), "original target untouched");
        }

        @Test
        void write_pathWithSpaces_createsParentDirsAndWritesFile() throws IOException {
            // Regression for #3850: the parent dir used to be created via double-quoted
            // command substitution, which the docker CLI corrupts on Windows hosts. The
            // single-quoted literal must survive real shell semantics, spaces included.
            Path target = tmpDir.resolve("my docs/new file.txt");

            WriteResult result =
                    new LocalShellSandboxFilesystem().write(RT, target.toString(), "hello");

            assertTrue(result.isSuccess(), "write with spaces should succeed: " + result.error());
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

            assertTrue(result.isSuccess(), "move with spaces should succeed: " + result.error());
            assertEquals("hello", Files.readString(target));
            assertFalse(Files.exists(source), "source must be moved, not copied");
        }

        @Test
        void edit_replaceAll_occurrencesParityBetweenNativeAndFallback() throws IOException {
            // Same input through both paths must report the same count and final content,
            // so the two implementations cannot drift.
            Path nativeFile = tmpDir.resolve("parity-native.txt");
            Files.writeString(nativeFile, "a b a b a");
            EditResult nativeResult =
                    new LocalShellSandboxFilesystem()
                            .edit(RT, nativeFile.toString(), "a", "x", true);

            Path fallbackFile = tmpDir.resolve("parity-fallback.txt");
            Files.writeString(fallbackFile, "a b a b a");
            EditResult fallbackResult =
                    new LocalShellFallbackFilesystem(false)
                            .edit(RT, fallbackFile.toString(), "a", "x", true);

            assertTrue(nativeResult.isSuccess(), "native: " + nativeResult.error());
            assertTrue(fallbackResult.isSuccess(), "fallback: " + fallbackResult.error());
            assertEquals(nativeResult.occurrences(), fallbackResult.occurrences());
            assertEquals(3, fallbackResult.occurrences());
            assertEquals(Files.readString(nativeFile), Files.readString(fallbackFile));
            assertEquals("x b x b x", Files.readString(fallbackFile));
        }
    }

    @Nested
    @EnabledOnOs({OS.LINUX, OS.MAC})
    class LocalShellWriteIntegrationTests {

        @TempDir Path tmpDir;

        @Test
        void editReturnsBoundedNativeHunksWithAbsoluteLineNumbers() throws IOException {
            LocalShellSandboxFilesystem fs = new LocalShellSandboxFilesystem();
            Assumptions.assumeTrue(fs.execute(RT, "python3 --version", null).isSuccess());
            Path path = tmpDir.resolve("native.txt");
            String repeated = "x\n".repeat(6000);
            Files.writeString(path, repeated + "keep\fme\nold\n" + repeated);
            EditResult edit = fs.edit(RT, path.toString(), "old", "new", false);
            assertTrue(edit.isSuccess(), edit.error());
            assertEquals(
                    "@@ -5999,7 +5999,7 @@\n x\n x\n keep\fme\n-old\n+new\n x\n x\n x\n",
                    edit.diffHunks());
            var large = fs.edit(RT, path.toString(), "new", "🌱".repeat(12000), false);
            assertTrue(large.isSuccess(), large.error());
            assertTrue(large.diffHunks().length() <= 16000);
            assertTrue(large.diffHunks().endsWith("[diff truncated]"));
        }

        @Test
        void nativeEditKeepsRoomForArgumentsNearTheCommandLimit() throws IOException {
            var fs = new LocalShellSandboxFilesystem();
            Assumptions.assumeTrue(fs.execute(RT, "python3 --version", null).isSuccess());
            Path path = tmpDir.resolve("large.txt");
            Files.writeString(path, "old");
            String replacement = "x".repeat(83_000);
            var edit = fs.edit(RT, path.toString(), "old", replacement, false);
            assertTrue(edit.isSuccess(), edit.error());
            assertEquals(replacement, Files.readString(path));
            assertEquals(1, edit.occurrences());
            assertTrue(edit.diffHunks().endsWith("[diff truncated]"));
        }

        @Test
        void nativeEditCountsAllRemovedLinesEvenWhenTruncated() throws IOException {
            var fs = new LocalShellSandboxFilesystem();
            Assumptions.assumeTrue(fs.execute(RT, "python3 --version", null).isSuccess());
            Path path = tmpDir.resolve("large.txt");
            Files.writeString(path, "x\n".repeat(10000));
            var edit = fs.edit(RT, path.toString(), "x\n", "", true);
            assertEquals(0, Files.size(path));
            assertEquals(10000, edit.occurrences());
            assertTrue(edit.diffHunks().startsWith("@@ -1,10000 +0,0 @@\n"));
            assertTrue(edit.diffHunks().endsWith("[diff truncated]"));
        }

        @Test
        void nativeEditKeepsSharedContextOnce() throws IOException {
            var fs = new LocalShellSandboxFilesystem();
            Assumptions.assumeTrue(fs.execute(RT, "python3 --version", null).isSuccess());
            Path path = tmpDir.resolve("context.txt");
            String gap = "m".repeat(9000);
            Files.writeString(path, "old\n" + gap + "\nold\n");
            var edit = fs.edit(RT, path.toString(), "old", "new", true);
            assertEquals(
                    "@@ -1,3 +1,3 @@\n-old\n+new\n " + gap + "\n-old\n+new\n", edit.diffHunks());
        }

        @Test
        void lsIncludesHiddenFilesWithoutDotEntries() throws IOException {
            Files.writeString(tmpDir.resolve(".hidden.txt"), "hidden");
            Files.writeString(tmpDir.resolve("visible.txt"), "visible");
            Files.createDirectory(tmpDir.resolve(".config"));
            var result = new LocalShellSandboxFilesystem().ls(RT, tmpDir.toString());

            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    Set.of(".hidden.txt", "visible.txt", ".config"),
                    result.entries().stream()
                            .map(info -> Path.of(info.path()).getFileName().toString())
                            .collect(Collectors.toSet()));
        }

        @Test
        void grepMissingDirectoryReportsCommandFailure() {
            var fs = new LocalShellSandboxFilesystem();
            var result = fs.grep(RT, "needle", tmpDir.resolve("missing").toString(), null);

            assertFalse(result.isSuccess(), "an unreadable search root must not look empty");
        }

        @Test
        void grepReportsMissingRootWhenExitCodeIsLost() {
            var fs = localShellAsPlainText("");
            String missing = tmpDir.resolve("missing").toString();

            for (String glob : new String[] {null, "*.txt"}) {
                var result = fs.grep(RT, "needle", missing, glob);
                assertFalse(result.isSuccess(), "glob filter: " + glob);
                assertTrue(result.error().contains("missing"), result.error());
                assertTrue(result.error().contains("No such file"), result.error());
            }
        }

        @Test
        void grepGlobReportsFailureOfNonFinalBatchEvenWhenFindReturnsZero() throws IOException {
            Path good = Files.writeString(tmpDir.resolve("good file.txt"), "needle");
            Path missing = tmpDir.resolve("vanished file.txt");
            // Reproduce BusyBox 1.36: run a failed -exec batch and then return only the last
            // batch's status. The first batch has a match as well as an unreadable operand.
            String setup =
                    """
                    find() {
                      shift 7
                      [ "$5" = '{}' ] && [ "$6" = '+' ] || return 9
                      "$1" "$2" "$3" "$4" %s %s
                      "$1" "$2" "$3" "$4" %s
                    }
                    """
                            .formatted(
                                    FilesystemUtils.shellQuote(missing.toString()),
                                    FilesystemUtils.shellQuote(good.toString()),
                                    FilesystemUtils.shellQuote(good.toString()));
            var fs = localShellWithSetup(setup, false);

            var result = fs.grep(RT, "needle", tmpDir.toString(), "*.txt");

            assertFalse(result.isSuccess(), "a later match must not mask a failed batch");
            assertTrue(result.error().contains("vanished file.txt"), result.error());
        }

        @Test
        void grepPreservesMatchTextWhenExitCodeIsLost() throws IOException {
            String text = "needle {\"exitCode\":0,\"stdout\":\"not the match\"}  ";
            Files.writeString(tmpDir.resolve("with ' spaces.txt"), text + "\n");
            var fs = localShellAsPlainText("");

            for (String glob : new String[] {null, "*.txt"}) {
                var result = fs.grep(RT, "needle", tmpDir.toString(), glob);
                assertTrue(result.isSuccess(), result.error());
                assertEquals(1, result.matches().size());
                assertEquals(text, result.matches().get(0).text());
                var noMatch = fs.grep(RT, "absent", tmpDir.toString(), glob);
                assertTrue(noMatch.isSuccess(), noMatch.error());
                assertTrue(noMatch.matches().isEmpty());
            }
        }

        @Test
        void grepNoMatchRemainsSuccessful() throws IOException {
            Files.writeString(tmpDir.resolve("file.txt"), "other content");
            var fs = new LocalShellSandboxFilesystem();
            var result = fs.grep(RT, "needle", tmpDir.toString(), null);

            assertTrue(result.isSuccess(), result.error());
            assertTrue(result.matches().isEmpty());
        }

        @Test
        void grepGlobTreatsFindSyntaxAsLiteralSearchText() throws IOException {
            Path file = tmpDir.resolve("a ' b.txt");
            Files.writeString(file, "{}\nx{}y\n;\n+");
            var fs = new LocalShellSandboxFilesystem();
            for (String pattern : List.of("{}", "x{}y", ";", "+")) {
                var result = fs.grep(RT, pattern, tmpDir.toString(), "*.txt");
                assertTrue(result.isSuccess(), pattern + ": " + result.error());
                assertTrue(
                        result.matches().stream()
                                .anyMatch(match -> match.text().contains(pattern)));
                assertTrue(
                        result.matches().stream()
                                .allMatch(match -> match.path().equals(file.toString())));
            }
        }

        @Test
        void grepGlobFollowsOnlyTheSearchRootSymlink() throws IOException {
            Path directory = Files.createDirectory(tmpDir.resolve("target"));
            Path file = directory.resolve("file.txt");
            Files.writeString(file, "needle");
            Path directoryLink = Files.createSymbolicLink(tmpDir.resolve("link"), directory);
            Path fileLink = Files.createSymbolicLink(tmpDir.resolve("link.txt"), file);
            var fs = new LocalShellSandboxFilesystem();
            for (Path root : List.of(directoryLink, fileLink)) {
                var result = fs.grep(RT, "needle", root.toString(), "*.txt");
                assertTrue(result.isSuccess(), result.error());
                assertEquals(1, result.matches().size(), root.toString());
                assertEquals("needle", result.matches().get(0).text());
            }
            Files.createSymbolicLink(directory.resolve("nested-link.txt"), file);
            assertEquals(1, fs.grep(RT, "needle", directory.toString(), "*.txt").matches().size());
        }

        @Test
        void globMissingDirectoryReportsCommandFailure() {
            var fs = new LocalShellSandboxFilesystem();
            var result = fs.glob(RT, "*.txt", tmpDir.resolve("missing").toString());

            assertFalse(result.isSuccess(), "find errors must survive the output pipeline");
        }

        @Test
        void globReportsFindFailureWhenExitCodeIsLost() throws IOException {
            Files.createFile(tmpDir.resolve("partial.txt"));
            var fs =
                    localShellAsPlainText(
                            "find() { command find \"$@\"; "
                                    + "printf 'find: permission denied\\n' >&2; return 1; }; ");

            var result = fs.glob(RT, "*.txt", tmpDir.toString());

            assertFalse(result.isSuccess(), "find diagnostics and partial paths are not results");
            assertTrue(result.error().contains("permission denied"), result.error());
        }

        @Test
        void globDoesNotListFindWarningsAsFiles() throws IOException {
            Path file = Files.writeString(tmpDir.resolve("with ' spaces.txt"), "content");
            Path first = Files.createFile(tmpDir.resolve("first.txt"));
            var fs =
                    localShellAsPlainText(
                            "find() { printf 'find: warning\\n' >&2; command find \"$@\"; }; ");

            var result = fs.glob(RT, "*.txt", tmpDir.toString());

            assertTrue(result.isSuccess(), result.error());
            assertEquals(
                    List.of(first.toString(), file.toString()),
                    result.matches().stream().map(FileInfo::path).toList());
        }

        @Test
        void searchRejectsPartialOutputWithoutCompletion() {
            var fs =
                    new FixedResponseFilesystem(
                            new ExecuteResponse("/workspace/partial.txt:1:needle\n", 0, false));

            assertFalse(fs.glob(RT, "*.txt", "/workspace").isSuccess());
            assertFalse(fs.grep(RT, "needle", "/workspace", null).isSuccess());
        }

        @Test
        void readMarkerTextAsFileContent() throws IOException {
            var file = tmpDir.resolve("file.txt");
            var fs = localShellAsPlainText("");
            var missing = fs.read(RT, file.toString(), 0, 1);
            assertFalse(missing.isSuccess());
            assertEquals("File '" + file + "' not found", missing.error());

            var directory = Files.createDirectory(tmpDir.resolve("notes.txt"));
            var notRegular = fs.read(RT, directory.toString(), 0, 1);
            assertFalse(notRegular.isSuccess());
            assertTrue(notRegular.error().contains("not a regular file"), notRegular.error());

            Files.writeString(file, "");
            var empty = fs.read(RT, file.toString(), 0, 1);
            assertTrue(empty.isSuccess(), empty.error());
            assertEquals(
                    "System reminder: File exists but has empty contents",
                    empty.fileData().content());

            var lines = List.of("M", "E", "D");
            Files.writeString(file, String.join("\n", lines));
            for (int i = 0; i < lines.size(); i++) {
                var line = fs.read(RT, file.toString(), i, 1);
                assertTrue(line.isSuccess(), line.error());
                assertEquals(lines.get(i), line.fileData().content());
            }
        }

        @Test
        void readDoesNotReturnPartialContentWhenExitCodeIsLost() throws IOException {
            var file = tmpDir.resolve("file.txt");
            Files.writeString(file, "actual content");
            var fs = localShellAsPlainText("sed() { printf 'incomplete\\nD\\n'; return 1; }; ");

            var result = fs.read(RT, file.toString(), 0, 1);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("Error reading"));
        }

        @Test
        void readRejectsPartialMarkerContentWhenShellExitsBeforeCompletion() throws IOException {
            var file = Files.writeString(tmpDir.resolve("file.txt"), "actual content");
            var fs = localShellAsPlainText("sed() { printf 'first\\nD\\n'; exit 1; }; ");

            var result = fs.read(RT, file.toString(), 0, 10);

            assertFalse(result.isSuccess(), "the shell exited without completing the read");
            assertTrue(result.error().contains("could not complete reading"));
        }

        @Test
        void readPreservesExecLikeJsonThroughAgentRunTextDecoder() throws IOException {
            var file = tmpDir.resolve("file.json");
            var fs =
                    new LocalShellSandboxFilesystem() {
                        @Override
                        public ExecuteResponse execute(
                                RuntimeContext context, String command, Integer timeoutSeconds) {
                            var result = super.execute(context, command, timeoutSeconds);
                            return decodeAgentRunText(result.output());
                        }
                    };
            for (String text :
                    List.of(
                            "{\"exitCode\":0,\"stdout\":\"not the file\"}",
                            "{\"exit_code\":7,\"output\":\"not the file\",\"stderr\":\"error\"}",
                            "{\"result\":{\"exitCode\":0,\"stdout\":\"not the file\"}}")) {
                Files.writeString(file, text + "\n");

                var result = fs.read(RT, file.toString(), 0, 10);

                assertTrue(result.isSuccess(), result.error());
                assertEquals(text, result.fileData().content());
            }
        }

        @Test
        void readPreservesMarkerLinesAndWhitespace() throws IOException {
            String text = "first\nD\nM\nE\nF\n\nlast  \n\n";
            var file = Files.writeString(tmpDir.resolve("file.txt"), text);

            var result = localShellAsPlainText("").read(RT, file.toString(), 0, 10);

            assertTrue(result.isSuccess(), result.error());
            assertEquals(text.substring(0, text.length() - 1), result.fileData().content());
        }

        @Test
        void readBeyondLastLineIsDataRatherThanEmptyFile() throws IOException {
            var file = Files.writeString(tmpDir.resolve("file.txt"), "one\n");

            var result = localShellAsPlainText("").read(RT, file.toString(), 10, 1);

            assertTrue(result.isSuccess(), result.error());
            assertEquals("", result.fileData().content());
        }

        @Test
        void readPreservesSedFailureDiagnosticWhenExitCodeIsLost() throws IOException {
            var file = Files.writeString(tmpDir.resolve("file.txt"), "actual content");
            var fs =
                    localShellAsPlainText(
                            "sed() { printf '%8192s\\n' 'partial file data'; "
                                    + "printf 'sed: permission denied\\n' >&2; return 7; }; ");

            var result = fs.read(RT, file.toString(), 0, 10);

            assertFalse(result.isSuccess());
            assertTrue(result.error().contains("permission denied"), result.error());
            assertTrue(result.error().length() < 2048, "do not return a page of partial data");
        }

        @Test
        void readRejectsMalformedCompletionFrames() throws IOException {
            var file = Files.writeString(tmpDir.resolve("file.txt"), "first\nD\n");
            for (String completion :
                    List.of("D:", "D:invalid", "X:0", "M:0", "E:0", "D:0\nextra")) {
                var fs =
                        new LocalShellSandboxFilesystem() {
                            @Override
                            public ExecuteResponse execute(
                                    RuntimeContext context,
                                    String command,
                                    Integer timeoutSeconds) {
                                var result = super.execute(context, command, timeoutSeconds);
                                String header =
                                        result.output().substring(0, result.output().indexOf('\n'));
                                int end = result.output().lastIndexOf("\n" + header);
                                return new ExecuteResponse(
                                        result.output().substring(0, end)
                                                + "\n"
                                                + header
                                                + completion
                                                + "\n",
                                        0,
                                        false);
                            }
                        };

                var result = fs.read(RT, file.toString(), 0, 10);

                assertFalse(result.isSuccess(), completion);
                assertTrue(result.error().contains("could not complete reading"), completion);
            }
        }

        @Test
        void readPreservesTransportFailureEvenWithCompleteFrame() throws IOException {
            var file = Files.writeString(tmpDir.resolve("file.txt"), "first\nD\n");
            for (boolean truncated : List.of(true, false)) {
                var fs =
                        new LocalShellSandboxFilesystem() {
                            @Override
                            public ExecuteResponse execute(
                                    RuntimeContext context,
                                    String command,
                                    Integer timeoutSeconds) {
                                var result = super.execute(context, command, timeoutSeconds);
                                return new ExecuteResponse(
                                        result.output(), 0, truncated, !truncated);
                            }
                        };

                var result = fs.read(RT, file.toString(), 0, 10);

                assertFalse(result.isSuccess());
                if (truncated) {
                    assertTrue(result.error().contains("truncated"), result.error());
                }
            }
        }

        private LocalShellSandboxFilesystem localShellAsPlainText(String setup) {
            // The AgentRun text response does not retain the command's exit code.
            return localShellWithSetup(setup, true);
        }

        private LocalShellSandboxFilesystem localShellWithSetup(
                String setup, boolean dropExitCode) {
            return new LocalShellSandboxFilesystem() {
                @Override
                public ExecuteResponse execute(
                        RuntimeContext context, String command, Integer timeoutSeconds) {
                    var result = super.execute(context, setup + command, timeoutSeconds);
                    return dropExitCode
                            ? new ExecuteResponse(result.output(), 0, result.truncated())
                            : result;
                }
            };
        }

        @Test
        void readMaximumLimitReturnsRemainingLines() throws IOException {
            var file = tmpDir.resolve("file.txt");
            Files.writeString(file, "first\nsecond\nthird");
            var fs = new LocalShellSandboxFilesystem();
            var result = fs.read(RT, file.toString(), 1, Integer.MAX_VALUE);

            assertTrue(result.isSuccess(), result.error());
            assertEquals("second\nthird", result.fileData().content());
        }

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

    /**
     * Mirrors AgentRunMcpChannel.parseExecPayload without introducing a Harness dependency on
     * the provider extension. Jackson accepts the first JSON object even with trailing text.
     */
    private static ExecuteResponse decodeAgentRunText(String text) {
        String trimmed = text.strip();
        int brace = trimmed.indexOf('{');
        if (brace >= 0) {
            try {
                JsonNode node = new ObjectMapper().readTree(trimmed.substring(brace));
                JsonNode nested = node.path("result");
                JsonNode source = nested.isObject() ? nested : node;
                if (source.has("exitCode") || source.has("exit_code")) {
                    int exit =
                            source.has("exitCode")
                                    ? source.path("exitCode").asInt(0)
                                    : source.path("exit_code").asInt(0);
                    String stdout =
                            source.has("stdout")
                                    ? source.path("stdout").asText("")
                                    : source.path("output").asText("");
                    String stderr = source.path("stderr").asText("");
                    return new ExecuteResponse(stdout + stderr, exit, false);
                }
            } catch (Exception ignored) {
                // AgentRun falls back to plain text when the first brace is not valid JSON.
            }
        }
        return new ExecuteResponse(text, 0, false);
    }

    private static final class EditSpyFilesystem extends BaseSandboxFilesystem {

        final List<String> downloadedPaths = new ArrayList<>();
        final List<Map.Entry<String, byte[]>> uploadedFiles = new ArrayList<>();
        String lastCommand;
        int executeCalls;
        private List<FileDownloadResponse> cannedDownload = List.of();
        private ExecuteResponse cannedExecute =
                new ExecuteResponse("__RESULT__{\"count\": 1}\n", 0, false);
        private String uploadFailure;
        private String transferUploadFailure;

        void withDownloadResult(List<FileDownloadResponse> responses) {
            this.cannedDownload = responses;
        }

        void withExecuteResult(ExecuteResponse response) {
            this.cannedExecute = response;
        }

        void withUploadFailure(String error) {
            this.uploadFailure = error;
        }

        /** Fail only non-param uploads (i.e. the transfer-phase re-upload of edited content). */
        void withTransferUploadFailure(String error) {
            this.transferUploadFailure = error;
        }

        @Override
        public String id() {
            return "edit-spy";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            executeCalls++;
            lastCommand = command;
            return cannedExecute;
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            uploadedFiles.addAll(files);
            List<FileUploadResponse> results = new ArrayList<>();
            for (Map.Entry<String, byte[]> entry : files) {
                if (uploadFailure != null || transferUploadFailure != null) {
                    String err = uploadFailure != null ? uploadFailure : transferUploadFailure;
                    results.add(FileUploadResponse.fail(entry.getKey(), err));
                } else {
                    results.add(FileUploadResponse.success(entry.getKey()));
                }
            }
            return results;
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            downloadedPaths.addAll(paths);
            return cannedDownload;
        }
    }

    private static final class FakeSandboxFilesystem extends BaseSandboxFilesystem {

        String globOutput =
                "FILE:/workspace/README.md\t1024\t1719300000\n"
                        + "FILE:/workspace/docs/guide.md\t512\t1719300000\n";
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
            if (command.contains(" -type f -name ") && command.contains("stat -c")) {
                int start = command.indexOf("{agentscope-search-");
                String tag = command.substring(start, command.indexOf('}', start) + 1);
                return new ExecuteResponse(tag + "\n" + globOutput + "\n" + tag + "0\n", 0, false);
            }
            return new ExecuteResponse("", 0, false);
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

    private static class LocalShellSandboxFilesystem extends BaseSandboxFilesystem {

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
            List<FileUploadResponse> results = new ArrayList<>();
            for (Map.Entry<String, byte[]> entry : files) {
                try {
                    Path dest = Path.of(entry.getKey());
                    if (dest.getParent() != null) {
                        Files.createDirectories(dest.getParent());
                    }
                    Files.write(dest, entry.getValue());
                    results.add(FileUploadResponse.success(entry.getKey()));
                } catch (IOException e) {
                    results.add(FileUploadResponse.fail(entry.getKey(), e.getMessage()));
                }
            }
            return results;
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            List<FileDownloadResponse> results = new ArrayList<>();
            for (String path : paths) {
                try {
                    byte[] content = Files.readAllBytes(Path.of(path));
                    results.add(FileDownloadResponse.success(path, content));
                } catch (IOException e) {
                    results.add(FileDownloadResponse.fail(path, e.getMessage()));
                }
            }
            return results;
        }
    }

    /**
     * Real-file backend that forces the transfer fallback (python3 "missing") and lets the test
     * choose the upload semantics: write-through (open the path, following a symlink) or
     * replace (remove the path first, breaking a symlink).
     */
    private static final class LocalShellFallbackFilesystem extends BaseSandboxFilesystem {

        private final boolean replaceOnUpload;

        LocalShellFallbackFilesystem(boolean replaceOnUpload) {
            this.replaceOnUpload = replaceOnUpload;
        }

        @Override
        public String id() {
            return "local-shell-no-python";
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            if (command.startsWith("python3 ")) {
                return new ExecuteResponse("python3: command not found", 127, false);
            }
            try {
                Process p =
                        new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
                String output =
                        new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                return new ExecuteResponse(output, p.waitFor(), false);
            } catch (Exception e) {
                return new ExecuteResponse("execute failed: " + e.getMessage(), 1, false);
            }
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            List<FileUploadResponse> results = new ArrayList<>();
            for (Map.Entry<String, byte[]> entry : files) {
                try {
                    Path dest = Path.of(entry.getKey());
                    if (dest.getParent() != null) {
                        Files.createDirectories(dest.getParent());
                    }
                    if (replaceOnUpload) {
                        Files.deleteIfExists(dest);
                    }
                    Files.write(dest, entry.getValue());
                    results.add(FileUploadResponse.success(entry.getKey()));
                } catch (IOException e) {
                    results.add(FileUploadResponse.fail(entry.getKey(), e.getMessage()));
                }
            }
            return results;
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            List<FileDownloadResponse> results = new ArrayList<>();
            for (String path : paths) {
                try {
                    results.add(
                            FileDownloadResponse.success(path, Files.readAllBytes(Path.of(path))));
                } catch (IOException e) {
                    results.add(FileDownloadResponse.fail(path, e.getMessage()));
                }
            }
            return results;
        }
    }
}
