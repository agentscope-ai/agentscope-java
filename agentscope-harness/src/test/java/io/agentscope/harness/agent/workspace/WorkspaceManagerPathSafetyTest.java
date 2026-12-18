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
package io.agentscope.harness.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceManagerPathSafetyTest {

    @Test
    void callerWithBlankConfigDoesNotInheritRootContent(@TempDir Path root) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path caller = Files.createDirectory(root.resolve("caller"));
        Files.writeString(workspace.resolve("AGENTS.md"), "rule from root");
        Files.writeString(caller.resolve("AGENTS.md"), "");
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new LocalFilesystem(caller))) {
            assertFalse(manager.readAgentsMd(RuntimeContext.empty()).contains("rule from root"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisabledOnOs(OS.WINDOWS)
    void globReadsLinkMetadataInAnAllowedExternalRoot(boolean useNamespace, @TempDir Path root)
            throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path project = Files.createDirectory(root.resolve("project"));
        Files.createDirectories(workspace.resolve("users/own"));
        Files.writeString(project.resolve("target.md"), "original text");
        Files.createSymbolicLink(project.resolve("alias.md"), Path.of("target.md"));
        String literalName = "note\\..\\literal.md";
        Files.createSymbolicLink(project.resolve(literalName), Path.of("target.md"));
        LocalFilesystem filesystem =
                new LocalFilesystem(
                        workspace,
                        LocalFsMode.ROOTED,
                        PathPolicy.of(project),
                        10,
                        useNamespace ? rc -> List.of("users", rc.getUserId()) : null);
        filesystem.namespaceBoundary(useNamespace);

        RuntimeContext rc = RuntimeContext.builder().userId("own").build();
        var files = filesystem.glob(rc, "*.md", project.toString()).matches();
        assertEquals(3, files.size());
        assertEquals(
                "original text".length(),
                files.stream()
                        .filter(file -> file.path().endsWith("alias.md"))
                        .findFirst()
                        .orElseThrow()
                        .size());
        assertTrue(files.stream().anyMatch(file -> file.path().endsWith("/literal.md")));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void globDoesNotReadMetadataThroughALinkToAnotherNamespace(@TempDir Path root)
            throws Exception {
        Path own = Files.createDirectories(root.resolve("users/own"));
        Path other = Files.createDirectories(root.resolve("users/other"));
        Files.writeString(own.resolve("public.md"), "own content");
        Files.writeString(other.resolve("private.md"), "other user's content");
        Files.createSymbolicLink(own.resolve("alias.md"), Path.of("../other/private.md"));
        RuntimeContext rc = RuntimeContext.builder().userId("own").build();
        LocalFilesystem filesystem =
                new LocalFilesystem(
                        root,
                        LocalFsMode.ROOTED,
                        PathPolicy.empty(),
                        10,
                        ctx -> List.of("users", ctx.getUserId()));
        filesystem.namespaceBoundary(true);

        assertThrows(SecurityException.class, () -> filesystem.read(rc, "alias.md", 0, 0));
        var files = filesystem.glob(rc, "*.md", "/").matches();
        assertEquals(1, files.size());
        assertEquals("public.md", Path.of(files.get(0).path()).getFileName().toString());
    }

    @Test
    void aMemoryReadDoesNotChangeLayersAfterFindingAnEmptyUpperFile(@TempDir Path root)
            throws Exception {
        Path upperDir = Files.createDirectories(root.resolve("upper/memory"));
        Path lowerDir = Files.createDirectories(root.resolve("lower/memory"));
        Path upperFile = Files.createFile(upperDir.resolve("today.md"));
        Files.writeString(lowerDir.resolve("today.md"), "older copy");
        LocalFilesystem upper =
                new LocalFilesystem(upperDir.getParent()) {
                    @Override
                    public ReadResult read(RuntimeContext rc, String path, int offset, int limit) {
                        ReadResult result = super.read(rc, path, offset, limit);
                        if ("memory/today.md".equals(path)) {
                            assertTrue(upperFile.toFile().delete());
                        }
                        return result;
                    }
                };
        OverlayFilesystem filesystem =
                new OverlayFilesystem(upper, new LocalFilesystem(lowerDir.getParent()));
        try (WorkspaceManager manager = new WorkspaceManager(root, filesystem)) {
            assertEquals("", manager.readMemoryFileUtf8(RuntimeContext.empty(), "memory/today.md"));
        }
    }

    @Test
    void workspaceWritesRejectRelativeTraversal(@TempDir Path root) throws Exception {
        Path base = root.resolve("base");
        Path template = base.resolve("template");
        Path backend = base.resolve("backend");
        Files.createDirectories(template);
        Files.createDirectories(backend);
        RuntimeContext rc = RuntimeContext.empty();

        try (WorkspaceManager manager =
                new WorkspaceManager(
                        template,
                        new LocalFilesystem(
                                backend, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> manager.writeUtf8WorkspaceRelative(rc, "../escape.txt", "ESCAPE_WRITE"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            manager.appendUtf8WorkspaceRelative(
                                    rc, "../../append-escape.txt", "ESCAPE_APPEND"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            manager.writeUtf8WorkspaceRelative(
                                    rc, "..\\windows-escape.txt", "ESCAPE_WINDOWS"));
        }

        assertFalse(Files.exists(base.resolve("escape.txt")));
        assertFalse(Files.exists(root.resolve("append-escape.txt")));
        assertFalse(Files.exists(base.resolve("windows-escape.txt")));
    }

    @Test
    void workspaceWritesAllowLogicalAbsoluteAndLiteralDoubleDotNames(@TempDir Path root)
            throws Exception {
        Path template = root.resolve("template");
        Path backend = root.resolve("backend");
        Files.createDirectories(template);
        Files.createDirectories(backend);

        try (WorkspaceManager manager =
                new WorkspaceManager(
                        template,
                        new LocalFilesystem(
                                backend, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null))) {
            manager.writeUtf8WorkspaceRelative(
                    RuntimeContext.empty(), "/absolute-inside.txt", "ABSOLUTE");
            manager.writeUtf8WorkspaceRelative(
                    RuntimeContext.empty(), "some..dir/note.txt", "LITERAL");
        }

        assertEquals(
                "ABSOLUTE",
                Files.readString(backend.resolve("absolute-inside.txt"), StandardCharsets.UTF_8));
        assertEquals(
                "LITERAL",
                Files.readString(backend.resolve("some..dir/note.txt"), StandardCharsets.UTF_8));
    }
}
