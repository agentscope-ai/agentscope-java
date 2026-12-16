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
package io.agentscope.harness.agent.tool;

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertErrorKind;
import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertNoErrorMetadata;
import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.workspace.WorkspacePathNormalizer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link FilesystemTool}. */
class FilesystemToolTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    private AbstractFilesystem filesystem;
    private FilesystemTool tool;

    @BeforeEach
    void setUp() {
        filesystem = mock(AbstractFilesystem.class);
        tool = new FilesystemTool(filesystem);
    }

    /** Extracts the concatenated text output of a tool result. */
    private static String textOf(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(b -> b instanceof TextBlock)
                .map(b -> ((TextBlock) b).getText())
                .collect(Collectors.joining());
    }

    @Test
    void editFile_omittedReplaceAll_defaultsToFalse() {
        when(filesystem.edit(eq(RT), eq("f.txt"), eq("old"), eq("new"), eq(false)))
                .thenReturn(EditResult.ok("f.txt", 1));

        ToolResultBlock result = tool.editFile(RT, "f.txt", "old", "new", null);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).startsWith("Edited "));
        verify(filesystem).edit(RT, "f.txt", "old", "new", false);
    }

    @Test
    void editFile_replaceAllTrue_passesTrueToFilesystem() {
        when(filesystem.edit(eq(RT), eq("f.txt"), eq("old"), eq("new"), eq(true)))
                .thenReturn(EditResult.ok("f.txt", 2));

        ToolResultBlock result = tool.editFile(RT, "f.txt", "old", "new", true);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("2 replacement"));
        verify(filesystem).edit(RT, "f.txt", "old", "new", true);
    }

    @Test
    void listFiles_normalizesWindowsAbsoluteWorkspacePath() {
        WorkspacePathNormalizer normalizer =
                WorkspacePathNormalizer.of(
                        "D:\\workspace\\my-learn\\agentscope-v2\\.agentscope\\workspace");
        tool = new FilesystemTool(filesystem, normalizer);

        when(filesystem.ls(RT, "memory"))
                .thenReturn(LsResult.success(List.of(FileInfo.ofDir("memory", ""))));

        ToolResultBlock result =
                tool.listFiles(
                        RT,
                        "D:\\workspace\\my-learn\\agentscope-v2\\.agentscope\\workspace\\memory");
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("[DIR]"));
        verify(filesystem).ls(RT, "memory");
    }

    @Test
    void sessionIsolation_absoluteAndRelativeWorkspacePathsResolveToSameFile(
            @TempDir Path workspace) {
        NamespaceFactory namespaceFactory = IsolationScope.SESSION.toNamespaceFactory();
        AbstractFilesystem filesystem =
                new LocalFilesystemSpec()
                        .isolationScope(IsolationScope.SESSION)
                        .toFilesystem(workspace, namespaceFactory);
        WorkspacePathNormalizer normalizer =
                WorkspacePathNormalizer.of(
                        workspace.toAbsolutePath().normalize().toString(), namespaceFactory);
        tool = new FilesystemTool(filesystem, normalizer);
        RuntimeContext runtimeContext = RuntimeContext.builder().sessionId("session-1").build();
        Path absolutePath = workspace.resolve("session-1/artifact.txt").toAbsolutePath();

        assertTrue(
                assertText(
                                tool.writeFile(runtimeContext, absolutePath.toString(), "artifact"),
                                ToolResultState.SUCCESS)
                        .startsWith("Written to "));
        assertTrue(Files.exists(absolutePath));
        assertFalse(Files.exists(workspace.resolve("session-1/session-1/artifact.txt")));
        assertEquals(
                "artifact",
                assertText(
                        tool.readFile(runtimeContext, "artifact.txt", null, null),
                        ToolResultState.SUCCESS));
        assertEquals(
                "artifact",
                assertText(
                        tool.readFile(runtimeContext, absolutePath.toString(), null, null),
                        ToolResultState.SUCCESS));
    }

    @Test
    void editClassificationIgnoresReplacementTextAndPathKeywords(@TempDir Path root)
            throws Exception {
        var local = new LocalFilesystem(root);
        var localTool = new FilesystemTool(local);
        for (String keyword : List.of("permission denied", "not found", "outside", "read-only")) {
            String path = keyword + ".txt";
            Files.writeString(root.resolve(path), keyword + "\n" + keyword);
            var result = localTool.editFile(RT, path, keyword, "fixed", false);
            assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, path);
            assertTrue(textOf(result).contains(keyword));
            assertErrorKind(
                    localTool.editFile(RT, path, "missing " + keyword, "fixed", false),
                    ToolErrorKind.INVALID_ARGUMENT,
                    path);
            assertErrorKind(
                    localTool.readFile(RT, "missing-" + path, null, null),
                    ToolErrorKind.NOT_FOUND,
                    "missing-" + path);
        }
    }

    @Test
    void controlledBackendErrorsRetainKindsWithoutScanningPayload() {
        String path = "permission denied not found.txt";
        for (var entry :
                Map.of(
                                "Permission denied: " + path, ToolErrorKind.PERMISSION_DENIED,
                                "Error editing file '" + path + "': Permission denied",
                                        ToolErrorKind.PERMISSION_DENIED,
                                "Edit conflict on '"
                                                + path
                                                + "' after 5 retries. Another writer is"
                                                + " concurrently modifying this file.",
                                        ToolErrorKind.CONFLICT,
                                "backend failure for " + path, ToolErrorKind.IO_ERROR)
                        .entrySet()) {
            when(filesystem.edit(RT, path, "old", "new", false))
                    .thenReturn(EditResult.fail(entry.getKey()));
            assertErrorKind(tool.editFile(RT, path, "old", "new", false), entry.getValue(), path);
        }
    }

    // ==================== Bug reproduction: listFiles ambiguous error message ====================

    @Test
    void listFiles_nonExistentPath_returnsError() {
        when(filesystem.ls(RT, "/nonexistent"))
                .thenReturn(LsResult.fail("Path does not exist: /nonexistent"));

        ToolResultBlock result = tool.listFiles(RT, "/nonexistent");
        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.NOT_FOUND, "/nonexistent");

        assertTrue(
                textOf(result).startsWith("Error:"), "should report error for non-existent path");
        assertTrue(
                textOf(result).contains("does not exist"), "error should mention 'does not exist'");
    }

    @Test
    void listFiles_filePath_returnsError() {
        when(filesystem.ls(RT, "/path/to/file.txt"))
                .thenReturn(LsResult.fail("Not a directory: /path/to/file.txt"));

        ToolResultBlock result = tool.listFiles(RT, "/path/to/file.txt");
        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, "/path/to/file.txt");

        assertTrue(textOf(result).startsWith("Error:"), "should report error for file path");
        assertTrue(
                textOf(result).contains("Not a directory"),
                "error should mention 'Not a directory'");
    }

    @Test
    void listFiles_emptyDirectory_returnsEmptyDirMessage() {
        when(filesystem.ls(RT, "/empty/dir")).thenReturn(LsResult.success(List.of()));

        ToolResultBlock result = tool.listFiles(RT, "/empty/dir");
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertEquals("Empty directory: /empty/dir", textOf(result));
    }

    @Test
    void readFile_omittedOffsetAndLimit_defaultToZero() {
        when(filesystem.read(eq(RT), eq("f.txt"), eq(0), eq(0)))
                .thenReturn(ReadResult.success(new FileData("hello", "utf-8")));

        ToolResultBlock result = tool.readFile(RT, "f.txt", null, null);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertEquals("hello", textOf(result));
        verify(filesystem).read(RT, "f.txt", 0, 0);
    }

    @Test
    void readFile_explicitOffsetAndLimit_arePassedThrough() {
        when(filesystem.read(eq(RT), eq("f.txt"), eq(2), eq(5)))
                .thenReturn(ReadResult.success(new FileData("world", "utf-8")));

        ToolResultBlock result = tool.readFile(RT, "f.txt", 2, 5);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertEquals("world", textOf(result));
        verify(filesystem).read(RT, "f.txt", 2, 5);
    }

    @Test
    void readFile_contentLookingLikeAnError_isStillSuccess() {
        // Regression for the textual-prefix heuristic: successfully reading a log file whose
        // content begins with "Error: " must not be reported as a failed tool call.
        when(filesystem.read(eq(RT), eq("app.log"), eq(0), eq(0)))
                .thenReturn(ReadResult.success(new FileData("Error: connection refused", "utf-8")));

        ToolResultBlock result = tool.readFile(RT, "app.log", null, null);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertEquals("Error: connection refused", textOf(result));
    }

    @Test
    void readFile_failure_reportsErrorState() {
        when(filesystem.read(eq(RT), eq("missing.txt"), eq(0), eq(0)))
                .thenReturn(ReadResult.fail("no such file"));

        ToolResultBlock result = tool.readFile(RT, "missing.txt", null, null);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.NOT_FOUND, "missing.txt");

        assertTrue(textOf(result).contains("no such file"));
    }

    @Test
    void writeFile_existingTargetIsAConflict() {
        when(filesystem.write(RT, "f.txt", "x")).thenReturn(WriteResult.alreadyExists("f.txt"));

        ToolResultBlock result = tool.writeFile(RT, "f.txt", "x");

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.CONFLICT, "f.txt");
    }

    @Test
    void successfulReadCarriesNoErrorMetadata() {
        when(filesystem.read(eq(RT), eq("f.txt"), eq(0), eq(0)))
                .thenReturn(ReadResult.success(new FileData("hello", "utf-8")));

        ToolResultBlock result = tool.readFile(RT, "f.txt", null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertNoErrorMetadata(result);
    }

    @Test
    void broadListingsAreBoundedAndExplicitlyTruncated() {
        var entries =
                java.util.stream.IntStream.range(0, 1000)
                        .mapToObj(i -> FileInfo.ofDir("directory-" + i, ""))
                        .toList();
        when(filesystem.glob(RT, "**/*", "."))
                .thenReturn(
                        io.agentscope.harness.agent.filesystem.model.GlobResult.success(entries));
        when(filesystem.ls(RT, ".")).thenReturn(LsResult.success(entries));
        for (ToolResultBlock result :
                List.of(tool.globFiles(RT, "**/*", "."), tool.listFiles(RT, "."))) {
            assertTrue(textOf(result).contains("truncated"));
            assertTrue(textOf(result).length() < 17000);
            assertTrue(textOf(result).lines().count() <= 202);
        }
    }

    @Test
    void hugeGrepLineCannotFloodModelContext() {
        when(filesystem.grep(RT, "pattern", ".", null))
                .thenReturn(
                        io.agentscope.harness.agent.filesystem.model.GrepResult.success(
                                List.of(
                                        new io.agentscope.harness.agent.filesystem.model.GrepMatch(
                                                "file", 1, "x".repeat(300000)))));
        ToolResultBlock result = tool.grepFiles(RT, "pattern", ".", null);
        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertTrue(textOf(result).contains("truncated"));
        assertTrue(textOf(result).length() < 17000);
    }

    @Test
    void grepFiles_omittedLimit_appliesServerDefaultAndReportsTruncation() {
        when(filesystem.grep(RT, "needle", ".", null))
                .thenReturn(GrepResult.success(grepMatches(FilesystemTool.DEFAULT_GREP_LIMIT + 1)));

        ToolResultBlock result = tool.grepFiles(RT, "needle", ".", null, null);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("file-99.txt:100:match-99"));
        assertFalse(textOf(result).contains("file-100.txt:101:match-100"));
        assertTrue(textOf(result).contains("showing 100 of 101 matches"));
    }

    @Test
    void grepFiles_explicitLimit_isApplied() {
        when(filesystem.grep(RT, "needle", ".", null))
                .thenReturn(GrepResult.success(grepMatches(3)));

        ToolResultBlock result = tool.grepFiles(RT, "needle", ".", null, 2);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("file-1.txt:2:match-1"));
        assertFalse(textOf(result).contains("file-2.txt:3:match-2"));
        assertTrue(textOf(result).contains("showing 2 of 3 matches"));
    }

    @Test
    void grepFiles_limitAboveMaximum_isCapped() {
        when(filesystem.grep(RT, "needle", ".", null))
                .thenReturn(
                        GrepResult.success(
                                IntStream.range(0, FilesystemTool.MAX_SEARCH_LIMIT + 1)
                                        .mapToObj(i -> new GrepMatch("f", i, "x"))
                                        .toList()));

        ToolResultBlock result = tool.grepFiles(RT, "needle", ".", null, Integer.MAX_VALUE);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertFalse(textOf(result).contains("f:1000:x"));
        assertTrue(textOf(result).contains("showing 1000 of 1001 matches"));
        assertTrue(textOf(result).contains("Hard maximum of 1000 reached"));
        assertFalse(textOf(result).contains("increase limit"));
    }

    @Test
    void grepFiles_nonPositiveLimit_isRejectedBeforeSearch() {
        ToolResultBlock result = tool.grepFiles(RT, "needle", ".", null, 0);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, null);

        assertEquals("Error: limit must be greater than 0", textOf(result));
        verifyNoInteractions(filesystem);
    }

    @Test
    void writeAndEditFile_exposeDiffOnlyInMetadata(@TempDir Path root) throws Exception {
        tool = new FilesystemTool(new LocalFilesystem(root));
        String content = "before\n".repeat(10) + "left old right\n" + "gap\n".repeat(12) + "old\n";
        ToolResultBlock created = tool.writeFile(RT, "demo.txt", content);
        assertEquals("Written to demo.txt", textOf(created));
        assertEquals("demo.txt", created.getMetadata().get("file_path"));
        assertEquals(1, created.getMetadata().get("occurrences"));
        String added = (String) created.getMetadata().get("diff");
        assertTrue(added.startsWith("--- /dev/null\n+++ b/demo.txt\n@@ -0,0 +1,24 @@\n+before\n"));
        ToolResultBlock conflict = tool.writeFile(RT, "demo.txt", "other");
        assertErrorKind(conflict, ToolErrorKind.CONFLICT, "demo.txt");
        assertFalse(conflict.getMetadata().containsKey("diff"));
        assertEquals(content, Files.readString(root.resolve("demo.txt")));

        ToolResultBlock edited = tool.editFile(RT, "demo.txt", "old", "a\nb", true);
        assertEquals("Edited demo.txt (2 replacement(s))", textOf(edited));
        assertEquals(2, edited.getMetadata().get("occurrences"));
        assertEquals("demo.txt", edited.getMetadata().get("file_path"));
        String diff = (String) edited.getMetadata().get("diff");
        assertTrue(diff.startsWith("--- a/demo.txt\n+++ b/demo.txt\n@@ -8,7 +8,8 @@\n"), diff);
        assertTrue(diff.contains("-left old right\n+left a\n+b right\n"), diff);
        assertTrue(diff.contains("@@ -21,4 +22,5 @@\n"), diff);
        assertTrue(diff.endsWith("-old\n+a\n+b\n"), diff);
        assertEquals(content.replace("old", "a\nb"), Files.readString(root.resolve("demo.txt")));
    }

    @Test
    void editFile_routedPath_usesPublicPathAndNormalizesCrLf(@TempDir Path root) {
        var route = new LocalFilesystem(root, true, 10, null);
        tool = new FilesystemTool(new CompositeFilesystem(filesystem, Map.of("notes/", route)));
        tool.writeFile(RT, "notes/f", "keep\r\nremove\r\nlast");
        var edit = tool.editFile(RT, "notes/f", "remove\r\n", "", false);
        assertEquals("notes/f", edit.getMetadata().get("file_path"));
        assertEquals(
                "--- a/notes/f\n"
                        + "+++ b/notes/f\n"
                        + "@@ -1,3 +1,2 @@\n"
                        + " keep\n"
                        + "-remove\n"
                        + " last\n"
                        + "\\ No newline at end of file\n",
                edit.getMetadata().get("diff"));
        verifyNoInteractions(filesystem);
    }

    @Test
    void writeAndEditFile_largeChanges_boundDiffWithoutTruncatingFile(@TempDir Path root)
            throws Exception {
        tool = new FilesystemTool(new LocalFilesystem(root));
        String large = "🌱".repeat(50000);
        ToolResultBlock write = tool.writeFile(RT, "large", large);
        assertEquals(large, Files.readString(root.resolve("large")));
        ToolResultBlock edit = tool.editFile(RT, "large", large, "ok", false);
        assertEquals("ok", Files.readString(root.resolve("large")));
        for (var result : List.of(write, edit)) {
            String diff = (String) result.getMetadata().get("diff");
            assertTrue(diff.length() <= 16000);
            assertTrue(diff.endsWith("[diff truncated]"));
            assertTrue(diff.codePoints().noneMatch(cp -> cp >= 0xd800 && cp <= 0xdfff));
        }
    }

    @Test
    void globFiles_local_sortsBeforePagingAndBreaksTiesByPath(@TempDir Path root) throws Exception {
        for (String name : List.of("z", "a", "recent")) {
            Path file = Files.writeString(root.resolve(name), name);
            Files.setLastModifiedTime(
                    file, FileTime.fromMillis(name.equals("recent") ? 2000 : 1000));
        }
        tool = new FilesystemTool(new LocalFilesystem(root));
        String first = textOf(tool.globFiles(RT, "*", ".", 2, 0));
        assertTrue(first.startsWith("recent (6 bytes)\na (1 bytes)\n"), first);
        assertTrue(first.contains("offset=2 and limit=2"), first);
        assertEquals("z (1 bytes)", textOf(tool.globFiles(RT, "*", ".", 2, 2)));
        assertEquals(
                "No matching files found",
                textOf(tool.globFiles(RT, "*", ".", 2, Integer.MAX_VALUE)));
    }

    @Test
    void globFiles_remote_comparesInstantsAndFallsBackToPathForUnknownTimes() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("test");
        store.put(ns, "/b", Map.of("content", "b"));
        store.put(ns, "/a", Map.of("content", "a", "modified_at", "unknown"));
        store.put(ns, "/x", Map.of("content", "x", "modified_at", "2026-01-01T08:00:00+08:00"));
        store.put(ns, "/z", Map.of("content", "z", "modified_at", "2026-01-01T00:00:00.123Z"));
        tool = new FilesystemTool(new RemoteFilesystem(store, ns));
        assertEquals(
                "/z (1 bytes)\n/x (1 bytes)\n/a (1 bytes)\n/b (1 bytes)",
                textOf(tool.globFiles(RT, "*", "/")));
    }

    @Test
    void globFiles_characterLimit_resumesAtFirstOmittedResult() {
        String path = "b".repeat(9000);
        when(filesystem.glob(RT, "*", "."))
                .thenReturn(
                        GlobResult.success(
                                List.of(
                                        FileInfo.ofFile("a".repeat(9000), 1, ""),
                                        FileInfo.ofFile(path, 2, ""))));
        assertTrue(textOf(tool.globFiles(RT, "*", ".", 10, null)).contains("offset=1"));
        assertEquals(path + " (2 bytes)", textOf(tool.globFiles(RT, "*", ".", 10, 1)));
    }

    @Test
    void globFiles_oversizedEntry_offersAnExplicitSkipOffset() {
        String path = "a".repeat(FilesystemTool.MAX_LISTING_CHARS);
        when(filesystem.glob(RT, "*", "."))
                .thenReturn(
                        GlobResult.success(
                                List.of(
                                        FileInfo.ofFile(path, 1, ""),
                                        FileInfo.ofFile("next", 1, ""))));
        String page = textOf(tool.globFiles(RT, "*", ".", 1, 0));
        assertTrue(page.contains("skip"), page);
        assertTrue(page.contains("offset=1"), page);
        assertEquals("next (1 bytes)", textOf(tool.globFiles(RT, "*", ".", 1, 1)));
    }

    @Test
    void writeAndEditFile_truncatedHunks_countAllChangedLines(@TempDir Path root) {
        tool = new FilesystemTool(new LocalFilesystem(root));
        var created = tool.writeFile(RT, "large", "x\n".repeat(10000));
        var edited = tool.editFile(RT, "large", "x\n", "", true);
        assertTrue(created.getMetadata().get("diff").toString().contains("@@ -0,0 +1,10000 @@"));
        assertTrue(edited.getMetadata().get("diff").toString().contains("@@ -1,10000 +0,0 @@"));
        assertEquals(10000, edited.getMetadata().get("occurrences"));
    }

    @Test
    void globFiles_negativeOffset_rejectsBeforeSearch() {
        var result = tool.globFiles(RT, "*", ".", null, -1);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, null);
        verifyNoInteractions(filesystem);
    }

    @Test
    void globFiles_omittedLimit_appliesServerDefaultAndReportsTruncation() {
        when(filesystem.glob(RT, "**/*.txt", "."))
                .thenReturn(GlobResult.success(files(FilesystemTool.DEFAULT_GLOB_LIMIT + 1)));

        ToolResultBlock result = tool.globFiles(RT, "**/*.txt", ".", null);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("file-199.txt (199 bytes)"));
        assertFalse(textOf(result).contains("file-200.txt (200 bytes)"));
        assertTrue(textOf(result).contains("showing 200 of 201 files"));
    }

    @Test
    void searchOverloads_useDefaultLimitsForDirectCallers() {
        when(filesystem.grep(RT, "needle", ".", null))
                .thenReturn(GrepResult.success(grepMatches(1)));
        when(filesystem.glob(RT, "*.txt", ".")).thenReturn(GlobResult.success(files(1)));

        assertEquals("file-0.txt:1:match-0", textOf(tool.grepFiles(RT, "needle", ".", null)));
        assertEquals("file-0.txt (0 bytes)", textOf(tool.globFiles(RT, "*.txt", ".")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchToolSchemas_exposeLimitAsOptional() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);

        for (String toolName : List.of("grep_files", "glob_files")) {
            AgentTool registered = toolkit.getTool(toolName);
            Map<String, Object> schema = registered.getParameters();
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            List<String> required = (List<String>) schema.get("required");

            assertTrue(properties.containsKey("limit"));
            assertFalse(required.contains("limit"));
            if (toolName.equals("glob_files")) {
                assertTrue(properties.containsKey("offset"));
                assertFalse(required.contains("offset"));
            }
        }
    }

    @Test
    void grepSchemaDescribesLiteralSearchAndFollowupTools() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);
        var schema =
                toolkit.getToolSchemas().stream()
                        .filter(candidate -> candidate.getName().equals("grep_files"))
                        .findFirst()
                        .orElseThrow();

        assertTrue(schema.getDescription().contains("literal text, not a regular expression"));
        assertTrue(schema.getDescription().contains("path:line:text"));
        assertTrue(schema.getDescription().contains("glob_files"));
        assertTrue(schema.getDescription().contains("read_file"));
        assertTrue(schema.getDescription().contains("surrounding context"));
    }

    @Test
    void explicitGlobLimitAboveDefault_stillRespectsCharacterBudget() {
        when(filesystem.glob(RT, "**/*.txt", ".")).thenReturn(GlobResult.success(files(351)));

        ToolResultBlock result = tool.globFiles(RT, "**/*.txt", ".", 350);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("file-349.txt (349 bytes)"));
        assertFalse(textOf(result).contains("file-350.txt (350 bytes)"));
        assertTrue(textOf(result).contains("showing 350 of 351 files"));
        assertTrue(textOf(result).length() < 17000);
    }

    @Test
    void characterBudget_reportsActualCountInsteadOfRequestedLimit() {
        when(filesystem.grep(RT, "needle", ".", null))
                .thenReturn(
                        GrepResult.success(
                                List.of(
                                        new GrepMatch("small", 1, "match"),
                                        new GrepMatch("large", 2, "x".repeat(300000)),
                                        new GrepMatch("last", 3, "match"))));

        ToolResultBlock result = tool.grepFiles(RT, "needle", ".", null, 1000);
        assertEquals(ToolResultState.SUCCESS, result.getState());

        assertTrue(textOf(result).contains("small:1:match"));
        assertTrue(textOf(result).contains("showing 1 of 3 matches"));
        assertTrue(textOf(result).contains("character limit"));
        assertFalse(textOf(result).contains("increase limit"));
        assertTrue(textOf(result).length() < 17000);
    }

    @Test
    void writeFile_rejectsHistoryOmissionSentinelBeforeTouchingFilesystem() {
        String echoed =
                "<!DOCTYPE html>\n<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=4096>>"
                        + " (history view only)";

        ToolResultBlock result = tool.writeFile(RT, "artifacts/report.html", echoed);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, "artifacts/report.html");
        assertTrue(textOf(result).contains("history compaction omission placeholder"));
        verifyNoInteractions(filesystem);
    }

    @Test
    void editFile_rejectsSentinelInNewStringButAllowsCleaningOldString() {
        String echoed =
                "<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=4096>> (history view only)";

        ToolResultBlock rejected = tool.editFile(RT, "f.py", "print(1)", echoed, false);
        assertEquals(ToolResultState.ERROR, rejected.getState());
        assertErrorKind(rejected, ToolErrorKind.INVALID_ARGUMENT, "f.py");
        verifyNoInteractions(filesystem);

        when(filesystem.edit(eq(RT), eq("f.py"), eq(echoed), eq("print(2)"), eq(false)))
                .thenReturn(EditResult.ok("f.py", 1));
        ToolResultBlock repaired = tool.editFile(RT, "f.py", echoed, "print(2)", false);
        assertEquals(ToolResultState.SUCCESS, repaired.getState());
        verify(filesystem).edit(RT, "f.py", echoed, "print(2)", false);
    }

    @Test
    void grepFiles_allowsSearchingForHistoryOmissionSentinel() {
        when(filesystem.grep(RT, "<<AGENTSCOPE_HISTORY_ARG_OMITTED", ".", null))
                .thenReturn(GrepResult.success(List.of(new GrepMatch("bad.html", 1, "hit"))));

        ToolResultBlock result =
                tool.grepFiles(RT, "<<AGENTSCOPE_HISTORY_ARG_OMITTED", ".", null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertTrue(textOf(result).contains("bad.html:1:hit"));
    }

    @Test
    void writeFile_rejectsConfiguredCustomTruncationTextAndAllowsNormalContent() {
        var customConfig =
                CompactionConfig.TruncateArgsConfig.builder()
                        .truncationText("...[custom history omission marker for tests]")
                        .build();
        FilesystemTool guarded =
                new FilesystemTool(
                        filesystem, null, FilesystemTool.DEFAULT_MAX_READ_CHARS, customConfig);

        ToolResultBlock rejected =
                guarded.writeFile(
                        RT,
                        "artifacts/stub.py",
                        "# -*- coding: utf-8 ...\n[custom history omission marker for tests]");
        assertEquals(ToolResultState.ERROR, rejected.getState());
        assertErrorKind(rejected, ToolErrorKind.INVALID_ARGUMENT, "artifacts/stub.py");
        verifyNoInteractions(filesystem);

        String normal = "# note: omitted empty rows; preview [truncated]\nprint('ok')\n";
        when(filesystem.write(RT, "artifacts/clean.py", normal))
                .thenReturn(WriteResult.ok("artifacts/clean.py"));
        ToolResultBlock allowed = guarded.writeFile(RT, "artifacts/clean.py", normal);
        assertEquals(ToolResultState.SUCCESS, allowed.getState());
    }

    private static List<GrepMatch> grepMatches(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> new GrepMatch("file-" + i + ".txt", i + 1, "match-" + i))
                .toList();
    }

    private static List<FileInfo> files(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> FileInfo.ofFile("file-" + i + ".txt", i, count - i))
                .toList();
    }
}
