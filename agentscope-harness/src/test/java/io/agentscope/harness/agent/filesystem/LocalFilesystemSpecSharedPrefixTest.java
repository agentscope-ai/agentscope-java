/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Shared workspace directories in local mode: readable by every tenant, copied on write. */
class LocalFilesystemSpecSharedPrefixTest {

    private static final RuntimeContext ALICE = user("alice");
    private static final RuntimeContext BOB = user("bob");

    @TempDir Path root;
    private Path workspace;
    private Path project;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(root.resolve("workspace"));
        project = Files.createDirectories(root.resolve("project"));
        put(workspace.resolve("docs/guide.md"), "shared guide");
    }

    @Test
    void sharedDirectoryIsInvisibleUntilConfigured() {
        AbstractFilesystem fs = build(new LocalFilesystemSpec());

        assertFalse(fs.exists(BOB, "docs/guide.md"));
    }

    @Test
    void everyTenantReadsSharedDirectory() throws IOException {
        put(workspace.resolve("templates/mail.txt"), "shared mail");
        AbstractFilesystem fs =
                build(
                        new LocalFilesystemSpec()
                                .addSharedPrefix("docs")
                                .addSharedPrefix("/templates/"));

        for (RuntimeContext tenant : List.of(ALICE, BOB)) {
            assertEquals("shared guide", read(fs, tenant, "docs/guide.md"));
            assertEquals("shared mail", read(fs, tenant, "templates/mail.txt"));
            assertEquals(List.of("docs/guide.md"), ls(fs, tenant, "docs"));
            assertEquals(List.of("docs/guide.md"), glob(fs, tenant, "**/*.md", "docs"));
            assertEquals(List.of("docs/guide.md"), grep(fs, tenant, "shared", "docs"));
        }
    }

    @Test
    void writesAreCopiedIntoTheCallersNamespace() throws IOException {
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));

        assertTrue(fs.edit(BOB, "docs/guide.md", "shared", "bob's", false).isSuccess());
        assertTrue(fs.write(BOB, "docs/notes.md", "bob notes").isSuccess());

        assertEquals("bob's guide", Files.readString(workspace.resolve("bob/docs/guide.md")));
        assertEquals("shared guide", Files.readString(workspace.resolve("docs/guide.md")));
        assertFalse(Files.exists(workspace.resolve("docs/notes.md")));
        assertEquals("bob's guide", read(fs, BOB, "docs/guide.md"));
        assertEquals(List.of("docs/guide.md", "docs/notes.md"), ls(fs, BOB, "docs"));
        assertEquals("shared guide", read(fs, ALICE, "docs/guide.md"));
        assertEquals(List.of("docs/guide.md"), ls(fs, ALICE, "docs"));
    }

    @Test
    void deleteDropsTheOverrideButNeverTheSharedFile() throws IOException {
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));
        assertTrue(fs.write(BOB, "docs/guide.md", "bob's guide").isSuccess());

        assertTrue(fs.delete(BOB, "docs/guide.md").isSuccess());
        assertEquals("shared guide", read(fs, BOB, "docs/guide.md"));

        assertFalse(fs.delete(BOB, "docs/guide.md").isSuccess());
        assertEquals("shared guide", Files.readString(workspace.resolve("docs/guide.md")));
    }

    @Test
    void enumerationFromTheRootDoesNotExposeOtherWorkspaceContent() throws IOException {
        put(workspace.resolve("alice/private.md"), "shared secret of alice");
        put(workspace.resolve("unlisted/internal.md"), "shared internal");
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));

        assertEquals(List.of("docs"), ls(fs, BOB, "/"));
        assertEquals(List.of("docs/guide.md"), glob(fs, BOB, "**/*.md", "/"));
        assertEquals(List.of("docs/guide.md"), grep(fs, BOB, "shared", null));
        assertThrows(
                IllegalArgumentException.class, () -> fs.exists(BOB, "docs/../alice/private.md"));
        assertFalse(fs.exists(BOB, "alice/private.md"));
    }

    @Test
    void sharedDirectoryOverridesTheProjectDirectoryOfTheSameName() throws IOException {
        put(project.resolve("docs/guide.md"), "project guide");
        put(project.resolve("docs/api.md"), "project api");
        put(project.resolve("README.md"), "project readme");
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));

        assertEquals("shared guide", read(fs, BOB, "docs/guide.md"));
        assertEquals("project api", read(fs, BOB, "docs/api.md"));
        assertEquals("project readme", read(fs, BOB, "README.md"));
        assertEquals(List.of("docs/api.md", "docs/guide.md"), ls(fs, BOB, "docs"));
    }

    @Test
    void workspaceNestedInsideTheProjectDirectoryStaysHidden() throws IOException {
        // The project directory of the shared name is an ancestor of the workspace itself.
        workspace = Files.createDirectories(project.resolve("docs/ws"));
        put(workspace.resolve("docs/guide.md"), "shared guide");
        put(workspace.resolve("alice/private.md"), "shared secret of alice");
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));

        assertEquals("shared guide", read(fs, BOB, "docs/guide.md"));
        assertEquals(List.of("docs/guide.md"), ls(fs, BOB, "docs"));
        assertEquals(List.of("docs/guide.md"), glob(fs, BOB, "**/*.md", "/"));
        assertEquals(List.of("docs/guide.md"), grep(fs, BOB, "shared", null));
        assertFalse(fs.exists(BOB, "docs/ws/alice/private.md"));
    }

    @Test
    void missingSharedDirectoryDoesNotBreakEnumeration() throws IOException {
        put(project.resolve("README.md"), "project readme");
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("templates/"));

        assertEquals(List.of(), ls(fs, BOB, "templates"));
        assertEquals(List.of("README.md"), glob(fs, BOB, "**/*.md", "/"));
        assertEquals(List.of("README.md"), grep(fs, BOB, "project", null));
        assertTrue(fs.write(BOB, "templates/mail.txt", "bob mail").isSuccess());
        assertEquals(List.of("templates/mail.txt"), ls(fs, BOB, "templates"));
    }

    @Test
    void projectWritableKeepsSharedDirectoryWritesInTheWorkspace() throws IOException {
        AbstractFilesystem fs =
                build(new LocalFilesystemSpec().projectWritable(true).addSharedPrefix("docs/"));

        assertTrue(fs.edit(BOB, "docs/guide.md", "shared", "bob's", false).isSuccess());
        assertTrue(fs.write(BOB, "docs/notes.md", "bob notes").isSuccess());
        assertTrue(fs.write(BOB, "src/App.java", "class App {}").isSuccess());

        assertEquals("bob's guide", Files.readString(workspace.resolve("bob/docs/guide.md")));
        assertEquals("bob notes", Files.readString(workspace.resolve("bob/docs/notes.md")));
        assertTrue(Files.isRegularFile(project.resolve("bob/src/App.java")));
        assertFalse(Files.exists(project.resolve("bob/docs")));
        assertEquals("shared guide", read(fs, ALICE, "docs/guide.md"));
    }

    @Test
    void shellStaysAvailable() {
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));

        ExecuteResponse response =
                assertInstanceOf(AbstractSandboxFilesystem.class, fs).execute(BOB, "echo ok", null);

        assertEquals(0, response.exitCode());
        assertTrue(response.output().contains("ok"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"docs", "Docs", "docs/nested"})
    void tenantWhoseNamespaceIsASharedDirectoryIsRefused(String userId) throws IOException {
        // Its private files would be shared, and its writes would change the shared originals.
        AbstractFilesystem fs = build(new LocalFilesystemSpec().addSharedPrefix("docs/"));
        RuntimeContext tenant = user(userId);

        assertThrows(SecurityException.class, () -> fs.write(tenant, "guide.md", "overwritten"));
        assertEquals("shared guide", Files.readString(workspace.resolve("docs/guide.md")));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {"", " ", "/", ".", "./", "..", "../docs", "docs/../../x", "docs\\..\\x"})
    void invalidPrefixIsRejected(String prefix) {
        LocalFilesystemSpec spec = new LocalFilesystemSpec();

        assertThrows(IllegalArgumentException.class, () -> spec.addSharedPrefix(prefix));
    }

    @Test
    void sessionJournalCannotBeShared() {
        LocalFilesystemSpec spec = new LocalFilesystemSpec();

        assertThrows(
                IllegalArgumentException.class, () -> spec.addSharedPrefix(".agentscope-runtime/"));
    }

    private AbstractFilesystem build(LocalFilesystemSpec spec) {
        return spec.project(project)
                .isolationScope(IsolationScope.USER)
                .toFilesystem(workspace, IsolationScope.USER.toNamespaceFactory());
    }

    private static RuntimeContext user(String userId) {
        return RuntimeContext.builder().userId(userId).build();
    }

    private static void put(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String read(AbstractFilesystem fs, RuntimeContext rc, String path) {
        ReadResult result = fs.read(rc, path, 0, 0);
        assertTrue(result.isSuccess(), result::error);
        return result.fileData().content().strip();
    }

    private static List<String> ls(AbstractFilesystem fs, RuntimeContext rc, String path) {
        LsResult result = fs.ls(rc, path);
        assertTrue(result.isSuccess(), result::error);
        return result.entries().stream()
                .map(FileInfo::path)
                .map(FilesystemUtils::entryKey)
                .sorted()
                .toList();
    }

    private static List<String> glob(
            AbstractFilesystem fs, RuntimeContext rc, String pattern, String path) {
        GlobResult result = fs.glob(rc, pattern, path);
        assertTrue(result.isSuccess(), result::error);
        return result.matches().stream()
                .map(FileInfo::path)
                .map(FilesystemUtils::entryKey)
                .sorted()
                .toList();
    }

    private static List<String> grep(
            AbstractFilesystem fs, RuntimeContext rc, String pattern, String path) {
        GrepResult result = fs.grep(rc, pattern, path, null);
        assertTrue(result.isSuccess(), result::error);
        return result.matches().stream()
                .map(GrepMatch::path)
                .map(FilesystemUtils::entryKey)
                .distinct()
                .sorted()
                .toList();
    }
}
