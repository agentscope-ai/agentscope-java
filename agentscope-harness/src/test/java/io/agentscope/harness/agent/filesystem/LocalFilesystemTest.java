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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class LocalFilesystemTest {

    @TempDir Path workspace;

    static Stream<Arguments> paging() {
        return Stream.of(
                Arguments.of(1, Integer.MAX_VALUE, "second\nthird\n"),
                Arguments.of(2, Integer.MAX_VALUE, "third\n"),
                Arguments.of(1, 1, "second"),
                Arguments.of(-1, Integer.MAX_VALUE, "first\nsecond\nthird\n"),
                Arguments.of(Integer.MIN_VALUE, 1, "first"),
                Arguments.of(1, 0, "second\nthird\n"),
                Arguments.of(1, -1, "second\nthird\n"),
                Arguments.of(1, Integer.MIN_VALUE, "second\nthird\n"),
                Arguments.of(3, Integer.MAX_VALUE, ""));
    }

    @ParameterizedTest
    @MethodSource("paging")
    void pagingReturnsTheRequestedRemainingLines(int offset, int limit, String expected)
            throws Exception {
        Files.writeString(workspace.resolve("lines.md"), "first\nsecond\nthird\n");
        LocalFilesystem fs = new LocalFilesystem(workspace, true, 10);

        ReadResult result = fs.read(RuntimeContext.empty(), "/lines.md", offset, limit);

        assertTrue(result.isSuccess(), result::error);
        assertEquals(expected, result.fileData().content());
    }

    @ParameterizedTest
    @ValueSource(ints = {4, Integer.MAX_VALUE})
    void pagingBeyondTheLastLineStillFails(int offset) throws Exception {
        Files.writeString(workspace.resolve("lines.md"), "first\nsecond\nthird\n");
        LocalFilesystem fs = new LocalFilesystem(workspace, true, 10);

        ReadResult result = fs.read(RuntimeContext.empty(), "/lines.md", offset, Integer.MAX_VALUE);

        assertFalse(result.isSuccess());
        assertEquals("Line offset " + offset + " exceeds file length (4 lines)", result.error());
    }

    @Test
    void listingAnUnreadableRequestedDirectoryReportsFailure() throws Exception {
        assumeTrue(Files.getFileStore(workspace).supportsFileAttributeView("posix"));
        Path locked = Files.createDirectory(workspace.resolve("locked"));
        Path file = locked.resolve("note.md");
        Files.writeString(file, "kept");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(locked);
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            assumeFalse(Files.isReadable(locked), "Requires a non-root permission-enforcing user");
            assertThrows(
                    IOException.class,
                    () -> {
                        try (var ignored = Files.newDirectoryStream(locked)) {
                            // Prove the failure occurs opening the requested directory.
                        }
                    });
            LocalFilesystem fs = new LocalFilesystem(workspace, true, 10);

            LsResult result = fs.ls(RuntimeContext.empty(), "/locked");

            assertFalse(
                    result.isSuccess(), "A denied listing must not look like an empty directory");
            assertTrue(result.error().contains("/locked"), result::error);
        } finally {
            Files.setPosixFilePermissions(locked, original);
        }
        assertEquals("kept", Files.readString(file));
    }

    @Test
    void deletingAReadableButNonWritableDirectoryReportsFailedEntry() throws Exception {
        assumeTrue(Files.getFileStore(workspace).supportsFileAttributeView("posix"));
        Path protectedDir = Files.createDirectory(workspace.resolve("protected"));
        Path file = protectedDir.resolve("note.md");
        Files.writeString(file, "kept");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(protectedDir);
        Files.setPosixFilePermissions(protectedDir, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(
                    Files.isWritable(protectedDir),
                    "Requires a non-root permission-enforcing user");
            try (var walk = Files.walk(protectedDir)) {
                assertEquals(
                        2, walk.count(), "The directory walk must succeed before deletion fails");
            }
            assertThrows(IOException.class, () -> Files.delete(file));
            LocalFilesystem fs = new LocalFilesystem(workspace, true, 10);

            WriteResult result = fs.delete(RuntimeContext.empty(), "/protected");

            assertFalse(result.isSuccess(), "A surviving child must not be reported as deleted");
            assertTrue(result.error().contains("/protected"), result::error);
            assertEquals("kept", Files.readString(file));
        } finally {
            Files.setPosixFilePermissions(protectedDir, original);
        }
    }

    @Test
    void listingStillSkipsAnUnreadableIndividualEntry() throws Exception {
        assumeTrue(Files.getFileStore(workspace).supportsFileAttributeView("posix"));
        Files.writeString(workspace.resolve("note.md"), "kept");
        Files.createSymbolicLink(workspace.resolve("broken"), Path.of("missing"));
        LocalFilesystem fs = new LocalFilesystem(workspace, true, 10);

        LsResult result = fs.ls(RuntimeContext.empty(), "/");

        assertTrue(result.isSuccess(), result::error);
        assertEquals(List.of("/note.md"), result.entries().stream().map(FileInfo::path).toList());
    }
}
