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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceManagerKnowledgeListingTest {

    @Test
    void managedReadsAndWritesUseTheExactKeysInTheRemoteCatalog() {
        var rc = RuntimeContext.empty();
        var fs = new RemoteFilesystem(new InMemoryStore(), List.of("files"));
        String nested = "knowledge/team/notes.md";
        String literal = "knowledge/team\\notes.md";
        try (var workspace = new WorkspaceManager(null, fs)) {
            workspace.writeUtf8WorkspaceRelative(rc, nested, "nested");
            workspace.writeUtf8WorkspaceRelative(rc, literal, "literal");
            assertEquals(List.of(nested, literal), workspace.listKnowledgeFileNames(rc));
            assertEquals("literal", workspace.readManagedWorkspaceFileUtf8(rc, literal));
            assertEquals("nested", workspace.readManagedWorkspaceFileUtf8(rc, nested));

            workspace.writeUtf8WorkspaceRelative(rc, "//report.md", "two");
            workspace.writeUtf8WorkspaceRelative(rc, "///report.md", "three");
            assertEquals("two", fs.read(rc, "//report.md", 0, 0).fileData().content());
            assertEquals("three", workspace.readManagedWorkspaceFileUtf8(rc, "///report.md"));
        }
    }

    @Test
    void listKnowledgeFilesReturnsLexicographicallySortedPathsAcrossNestedDirectories(
            @TempDir Path workspace) throws Exception {
        Path knowledge = workspace.resolve("knowledge");
        Files.createDirectories(knowledge.resolve("b/deep"));
        Files.createDirectories(knowledge.resolve("a/sub"));
        Files.writeString(knowledge.resolve("z-last.md"), "last");
        Files.writeString(knowledge.resolve("KNOWLEDGE.md"), "overview");
        Files.writeString(knowledge.resolve("b/deep/02.md"), "two");
        Files.writeString(knowledge.resolve("b/deep/01.md"), "one");
        Files.writeString(knowledge.resolve("a/spec.md"), "spec");
        Files.writeString(knowledge.resolve("a/sub/intro.md"), "intro");

        try (WorkspaceManager manager = new WorkspaceManager(workspace)) {
            List<String> actual =
                    manager.listKnowledgeFiles(RuntimeContext.empty()).stream()
                            .map(manager::toWorkspaceRelativeString)
                            .toList();
            assertEquals(
                    List.of(
                            "knowledge/KNOWLEDGE.md",
                            "knowledge/a/spec.md",
                            "knowledge/a/sub/intro.md",
                            "knowledge/b/deep/01.md",
                            "knowledge/b/deep/02.md",
                            "knowledge/z-last.md"),
                    actual);
        }
    }

    @Test
    void listKnowledgeFilesDeduplicatesAndSortsUnionOfFilesystemGlobAndLocalDisk(
            @TempDir Path workspace) throws Exception {
        Path knowledge = workspace.resolve("knowledge");
        Files.createDirectories(knowledge.resolve("z"));
        Files.createDirectories(knowledge.resolve("b"));
        Files.writeString(knowledge.resolve("z/local-z.md"), "local z");
        Files.writeString(knowledge.resolve("b/local.md"), "local b");

        RuntimeContext rc = RuntimeContext.empty();
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class);
        when(filesystem.glob(rc, "*", "knowledge"))
                .thenReturn(
                        GlobResult.success(
                                List.of(
                                        FileInfo.ofFile("knowledge\\c\\win.md", 10, ""),
                                        FileInfo.ofFile("/knowledge/a/remote.md", 10, ""),
                                        FileInfo.ofFile("knowledge/b/local.md", 10, ""))));

        try (WorkspaceManager manager = new WorkspaceManager(workspace, filesystem)) {
            List<String> actual =
                    manager.listKnowledgeFiles(rc).stream()
                            .map(manager::toWorkspaceRelativeString)
                            .toList();
            assertEquals(
                    List.of(
                            "knowledge/a/remote.md",
                            "knowledge/b/local.md",
                            "knowledge/c/win.md",
                            "knowledge/z/local-z.md"),
                    actual);
        }
    }
}
