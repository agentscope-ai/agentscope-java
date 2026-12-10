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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryResult;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.MemoryBackgroundTasks;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.skill.runtime.SkillLoadTool;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class HarnessAgentToolFilesystemTest {
    @TempDir Path temp;
    private static final RuntimeContext ALICE = caller("alice");
    private static final RuntimeContext BOB = caller("bob");
    private static final String LARGE_RESULT = "FULL_TOOL_OUTPUT_".repeat(200);

    @ParameterizedTest
    @ValueSource(strings = {"parent", "general-purpose", "shared-worker", "isolated-worker"})
    void separatesFileOperationsAndPropagatesToSubagents(String name) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Path userFiles = Files.createDirectories(temp.resolve("user-files"));
        var toolFs = userFilesystem(userFiles);
        HarnessAgent.Builder builder =
                builder(workspace, model(messages -> done()))
                        .toolFilesystem(toolFs)
                        .subagent(worker("shared-worker", WorkspaceMode.SHARED))
                        .subagent(worker("isolated-worker", WorkspaceMode.ISOLATED));
        try (HarnessAgent agent =
                "parent".equals(name)
                        ? builder.build()
                        : (HarnessAgent)
                                builder.buildSubagentEntries(workspace).stream()
                                        .filter(entry -> name.equals(entry.name()))
                                        .findFirst()
                                        .orElseThrow()
                                        .factory()
                                        .create(ALICE)) {
            assertNotSame(toolFs, agent.getWorkspaceManager().getFilesystem());
            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(ALICE, "runtime-only-secret.txt", "INTERNAL_ONLY");
            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(ALICE, "private.txt", "INTERNAL_ONLY");
            // The matching public name must not turn an internal absolute path into a public key.
            success(
                    call(
                            agent,
                            ALICE,
                            "write_file",
                            Map.of("path", "private.txt", "content", "USER_COPY")));
            assertEquals(
                    "USER_COPY",
                    text(call(agent, ALICE, "read_file", Map.of("path", "private.txt"))));
            success(
                    call(
                            agent,
                            ALICE,
                            "write_file",
                            Map.of("path", "report.txt", "content", "ALICE_REPORT")));
            assertEquals("ALICE_REPORT", Files.readString(userFiles.resolve("alice/report.txt")));
            assertFalse(agent.getWorkspaceManager().getFilesystem().exists(ALICE, "report.txt"));

            Path internal;
            try (var files = Files.walk(workspace)) {
                internal =
                        files.filter(p -> p.getFileName().toString().equals("private.txt"))
                                .findFirst()
                                .orElseThrow();
            }
            for (String path : List.of(internal.toString(), "../workspace/private.txt")) {
                error(call(agent, ALICE, "read_file", Map.of("path", path)));
                error(
                        call(
                                agent,
                                ALICE,
                                "write_file",
                                Map.of("path", path + ".new", "content", "BAD")));
                error(
                        call(
                                agent,
                                ALICE,
                                "edit_file",
                                Map.of(
                                        "path",
                                        path,
                                        "old_string",
                                        "INTERNAL_ONLY",
                                        "new_string",
                                        "BAD")));
                error(call(agent, ALICE, "list_files", Map.of("path", path)));
                assertFalse(
                        text(call(
                                        agent,
                                        ALICE,
                                        "grep_files",
                                        Map.of("pattern", "INTERNAL_ONLY", "path", path)))
                                .contains("INTERNAL_ONLY"));
                error(call(agent, ALICE, "glob_files", Map.of("pattern", "**/*", "path", path)));
            }
            String internalDirectory = internal.getParent().toString();
            error(call(agent, ALICE, "list_files", Map.of("path", internalDirectory)));
            // Local grep deliberately answers with an empty search for a refused path.
            assertEquals(
                    "No matches found",
                    text(
                            call(
                                    agent,
                                    ALICE,
                                    "grep_files",
                                    Map.of(
                                            "pattern",
                                            "INTERNAL_ONLY",
                                            "path",
                                            internalDirectory))));
            error(
                    call(
                            agent,
                            ALICE,
                            "glob_files",
                            Map.of("pattern", "**/*", "path", internalDirectory)));
            assertEquals("INTERNAL_ONLY", Files.readString(internal));
            assertFalse(Files.exists(Path.of(internal + ".new")));
            for (String nameOfTool : List.of("list_files", "glob_files", "grep_files")) {
                Map<String, Object> input =
                        switch (nameOfTool) {
                            case "glob_files" -> Map.of("pattern", "**/*", "path", ".");
                            case "grep_files" -> Map.of("pattern", "INTERNAL_ONLY");
                            default -> Map.of("path", ".");
                        };
                ToolResultBlock enumeration = call(agent, ALICE, nameOfTool, input);
                success(enumeration);
                String output = text(enumeration);
                assertFalse(output.contains("INTERNAL_ONLY"));
                assertFalse(output.contains("runtime-only-secret.txt"));
                if (!"grep_files".equals(nameOfTool))
                    assertTrue(output.contains("report.txt"), output);
            }
            error(call(agent, BOB, "read_file", Map.of("path", "report.txt")));
            success(
                    call(
                            agent,
                            BOB,
                            "write_file",
                            Map.of("path", "report.txt", "content", "BOB_REPORT")));
            assertEquals(
                    "ALICE_REPORT",
                    text(call(agent, ALICE, "read_file", Map.of("path", "report.txt"))));
            assertEquals(
                    "BOB_REPORT",
                    text(call(agent, BOB, "read_file", Map.of("path", "report.txt"))));
            error(
                    call(
                            agent,
                            BOB,
                            "read_file",
                            Map.of("path", userFiles.resolve("alice/report.txt").toString())));
        }
    }

    @Test
    void userFilesystemRejectsLinksIntoInternalWorkspace() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Files.writeString(workspace.resolve("private.txt"), "INTERNAL_LINK_SECRET");
        Path userFiles = Files.createDirectories(temp.resolve("user-files"));
        Path alice = Files.createDirectories(userFiles.resolve("alice"));
        try {
            Files.createSymbolicLink(alice.resolve("internal"), workspace);
        } catch (IOException | UnsupportedOperationException unsupported) {
            Assumptions.abort("Symbolic links unavailable: " + unsupported.getMessage());
        }
        try (HarnessAgent agent =
                builder(workspace, model(messages -> done()))
                        .toolFilesystem(userFilesystem(userFiles))
                        .build()) {
            error(call(agent, ALICE, "read_file", Map.of("path", "internal/private.txt")));
            error(
                    call(
                            agent,
                            ALICE,
                            "write_file",
                            Map.of("path", "internal/new.txt", "content", "BAD")));
            error(
                    call(
                            agent,
                            ALICE,
                            "edit_file",
                            Map.of(
                                    "path",
                                    "internal/private.txt",
                                    "old_string",
                                    "INTERNAL_LINK_SECRET",
                                    "new_string",
                                    "BAD")));
            error(call(agent, ALICE, "list_files", Map.of("path", "internal")));
            assertFalse(
                    text(call(
                                    agent,
                                    ALICE,
                                    "grep_files",
                                    Map.of("pattern", "INTERNAL_LINK_SECRET")))
                            .contains("INTERNAL_LINK_SECRET"));
            assertFalse(
                    text(call(agent, ALICE, "glob_files", Map.of("pattern", "**/*.txt")))
                            .contains("private.txt"));
            assertFalse(Files.exists(workspace.resolve("new.txt")));
            assertEquals(
                    "INTERNAL_LINK_SECRET", Files.readString(workspace.resolve("private.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void omittedOrResetToolFilesystemPreservesWorkspaceTools(boolean reset) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        HarnessAgent.Builder builder = builder(workspace, model(messages -> done()));
        if (reset)
            builder.toolFilesystem(userFilesystem(temp.resolve("unused"))).toolFilesystem(null);
        try (HarnessAgent agent = builder.build()) {
            success(
                    call(
                            agent,
                            ALICE,
                            "write_file",
                            Map.of("path", "report.txt", "content", "DEFAULT_BEHAVIOR")));
            assertEquals(
                    "DEFAULT_BEHAVIOR",
                    text(call(agent, ALICE, "read_file", Map.of("path", "report.txt"))));
            assertEquals("DEFAULT_BEHAVIOR", Files.readString(workspace.resolve("report.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void attachmentsAndEnvironmentUseToolFilesystem(boolean composite) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Files.writeString(workspace.resolve("notes.txt"), "INTERNAL_ATTACHMENT_SECRET");
        Path userFiles = Files.createDirectories(temp.resolve("user-files/alice"));
        Files.writeString(userFiles.resolve("notes.txt"), "USER_ATTACHMENT");
        AtomicReference<List<Msg>> seen = new AtomicReference<>();
        try (HarnessAgent agent =
                builder(
                                workspace,
                                model(
                                        messages -> {
                                            seen.set(messages);
                                            return done();
                                        }))
                        .toolFilesystem(
                                composite
                                        ? new CompositeFilesystem(
                                                userFilesystem(userFiles.getParent()), Map.of())
                                        : userFilesystem(userFiles.getParent()))
                        .build()) {
            agent.call(
                            new UserMessage(
                                    "Read @./notes.txt and @" + workspace.resolve("notes.txt")),
                            ALICE)
                    .block(Duration.ofSeconds(10));
            String messages =
                    seen.get().stream().map(Msg::getTextContent).collect(Collectors.joining("\n"));
            assertTrue(messages.contains("USER_ATTACHMENT"));
            assertFalse(messages.contains("INTERNAL_ATTACHMENT_SECRET"));
            assertTrue(messages.contains("separate user-files filesystem"));
            assertFalse(messages.contains("Workspace root for file operations:"));
        }
    }

    @Test
    void memoryKeepsInternalStorageAndContext() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Path userFiles = temp.resolve("user-files");
        AtomicReference<List<Msg>> seen = new AtomicReference<>();
        try (HarnessAgent agent =
                builder(
                                workspace,
                                model(
                                        messages -> {
                                            seen.set(messages);
                                            return done();
                                        }))
                        .enableLongTermMemory()
                        .disableMemoryHooks()
                        .toolFilesystem(userFilesystem(userFiles))
                        .build()) {
            success(
                    call(
                            agent,
                            ALICE,
                            "memory_save",
                            Map.of("content", "- MEMORY_FACT_FOR_ALICE")));
            assertTrue(
                    agent.getWorkspaceManager()
                            .readMemoryFileUtf8(ALICE, "MEMORY.md")
                            .contains("MEMORY_FACT_FOR_ALICE"));
            assertFalse(Files.exists(userFiles.resolve("alice/MEMORY.md")));
            error(call(agent, ALICE, "read_file", Map.of("path", "MEMORY.md")));
            assertTrue(
                    text(call(
                                    agent,
                                    ALICE,
                                    "memory_get",
                                    Map.of("path", "MEMORY.md", "startLine", 1, "endLine", 20)))
                            .contains("MEMORY_FACT_FOR_ALICE"));
            assertTrue(
                    text(call(
                                    agent,
                                    ALICE,
                                    "memory_search",
                                    Map.of("query", "MEMORY_FACT_FOR_ALICE")))
                            .contains("MEMORY_FACT_FOR_ALICE"));
            // A same-named user document cannot shadow or modify the internal memory.
            success(
                    call(
                            agent,
                            ALICE,
                            "write_file",
                            Map.of("path", "MEMORY.md", "content", "USER_DOCUMENT")));
            agent.call(new UserMessage("Use remembered preferences."), ALICE)
                    .block(Duration.ofSeconds(10));
            assertTrue(
                    seen.get().stream()
                            .map(Msg::getTextContent)
                            .collect(Collectors.joining())
                            .contains("MEMORY_FACT_FOR_ALICE"));
            assertTrue(
                    agent.getWorkspaceManager()
                            .readMemoryFileUtf8(ALICE, "MEMORY.md")
                            .contains("MEMORY_FACT_FOR_ALICE"));
            assertEquals("USER_DOCUMENT", Files.readString(userFiles.resolve("alice/MEMORY.md")));
        }
    }

    @Test
    void automaticMemoryFlushStillWritesInternalWorkspace() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Path userFiles = temp.resolve("user-files");
        Model memoryModel =
                model(
                        messages -> {
                            assertTrue(
                                    messages.stream()
                                            .map(Msg::getTextContent)
                                            .collect(Collectors.joining())
                                            .contains("AUTOMATIC_MEMORY_FACT"));
                            return List.of(
                                    TextBlock.builder()
                                            .text("- [user] AUTOMATIC_MEMORY_FACT")
                                            .build());
                        });
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("memory-tool-fs")
                        .workspace(workspace)
                        .abstractFilesystem(
                                new LocalFilesystem(
                                        workspace,
                                        LocalFsMode.ROOTED,
                                        PathPolicy.empty(),
                                        10,
                                        null))
                        .toolFilesystem(userFilesystem(userFiles))
                        .model(model(messages -> done()))
                        .memory(MemoryConfig.builder().model(memoryModel).build())
                        .disableShellTool()
                        .disableWebTools()
                        .stateStore(new InMemoryAgentStateStore())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            try {
                agent.call(new UserMessage("Remember AUTOMATIC_MEMORY_FACT."), ALICE)
                        .block(Duration.ofSeconds(10));
                assertTrue(MemoryBackgroundTasks.awaitQuiescence(10, TimeUnit.SECONDS));
                verify(memoryModel, atLeastOnce()).stream(anyList(), any(), any());
                try (var paths = Files.walk(workspace)) {
                    List<Path> ledgers =
                            paths.filter(
                                            p ->
                                                    p.getParent()
                                                                    .getFileName()
                                                                    .toString()
                                                                    .equals("memory")
                                                            && p.getFileName()
                                                                    .toString()
                                                                    .matches(
                                                                            "\\d{4}-\\d{2}-\\d{2}\\.md"))
                                    .toList();
                    assertEquals(1, ledgers.size());
                    assertTrue(Files.readString(ledgers.get(0)).contains("AUTOMATIC_MEMORY_FACT"));
                }
                assertFalse(Files.exists(userFiles.resolve("alice/MEMORY.md")));
                assertFalse(Files.exists(userFiles.resolve("alice/memory")));
            } finally {
                assertTrue(MemoryBackgroundTasks.awaitQuiescence(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void workspaceSkillsAndReferencesRemainLoadableThroughSkillTool() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        AtomicInteger round = new AtomicInteger();
        Model model =
                model(
                        messages -> {
                            int step = round.getAndIncrement();
                            if (step == 0) {
                                String context =
                                        messages.stream()
                                                .map(Msg::getTextContent)
                                                .collect(Collectors.joining());
                                var id =
                                        Pattern.compile("<skill-id>([^<]+)</skill-id>")
                                                .matcher(context);
                                assertTrue(id.find(), context);
                                return List.of(
                                        use(
                                                SkillLoadTool.TOOL_NAME,
                                                Map.of(
                                                        "skillId",
                                                        id.group(1),
                                                        "path",
                                                        "SKILL.md")));
                            }
                            if (step == 1) {
                                assertTrue(toolText(messages).contains("Read references/guide.md"));
                                String context =
                                        messages.stream()
                                                .map(Msg::getTextContent)
                                                .collect(Collectors.joining());
                                var id =
                                        Pattern.compile("<skill-id>([^<]+)</skill-id>")
                                                .matcher(context);
                                assertTrue(id.find());
                                return List.of(
                                        use(
                                                SkillLoadTool.TOOL_NAME,
                                                Map.of(
                                                        "skillId",
                                                        id.group(1),
                                                        "path",
                                                        "references/guide.md")));
                            }
                            assertTrue(toolText(messages).contains("INTERNAL_SKILL_GUIDE"));
                            return done();
                        });
        try (HarnessAgent agent =
                builder(workspace, model)
                        .toolFilesystem(userFilesystem(temp.resolve("user-files")))
                        .build()) {
            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            ALICE,
                            "skills/alpha/SKILL.md",
                            "---\n"
                                    + "name: alpha\n"
                                    + "description: Alpha skill\n"
                                    + "---\n"
                                    + "Read references/guide.md\n");
            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            ALICE, "skills/alpha/references/guide.md", "INTERNAL_SKILL_GUIDE");
            error(
                    call(
                            agent,
                            ALICE,
                            "read_file",
                            Map.of("path", "skills/alpha/references/guide.md")));
            agent.call(new UserMessage("Use alpha and its reference guide."), ALICE)
                    .block(Duration.ofSeconds(10));
            assertEquals(3, round.get());
        }
    }

    @Test
    void archivedToolResultCanBeReadBackWithoutWorkspaceAccess() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Path userFiles = temp.resolve("user-files");
        AtomicInteger round = new AtomicInteger();
        AtomicReference<String> archive = new AtomicReference<>();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new LargeOutputTool());
        Model model =
                model(
                        messages -> {
                            int step = round.getAndIncrement();
                            if (step == 0) return List.of(use("large_output", Map.of()));
                            if (step == 1) {
                                String output = toolText(messages);
                                assertTrue(output.contains("Tool output was too large"), output);
                                assertFalse(output.contains(LARGE_RESULT));
                                var path = Pattern.compile("saved to `([^`]+)`").matcher(output);
                                assertTrue(path.find(), output);
                                archive.set(path.group(1));
                                return List.of(use("read_file", Map.of("path", archive.get())));
                            }
                            assertTrue(toolText(messages).contains(LARGE_RESULT));
                            return done();
                        });
        try (HarnessAgent agent =
                builder(workspace, model)
                        .toolkit(toolkit)
                        .toolFilesystem(userFilesystem(userFiles))
                        .toolResultEviction(
                                ToolResultEvictionConfig.builder()
                                        .maxResultChars(100)
                                        .previewChars(10)
                                        .build())
                        .build()) {
            agent.call(new UserMessage("Retrieve the entire large output."), ALICE)
                    .block(Duration.ofSeconds(10));
            assertEquals(3, round.get());
            assertEquals(
                    LARGE_RESULT,
                    Files.readString(userFiles.resolve("alice").resolve(archive.get())));
            assertFalse(agent.getWorkspaceManager().getFilesystem().exists(ALICE, archive.get()));
            error(call(agent, BOB, "read_file", Map.of("path", archive.get())));
        }
    }

    @Test
    void artifactDeliveryCannotExportInternalFiles() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Files.writeString(workspace.resolve("report.txt"), "INTERNAL_ARTIFACT_SECRET");
        Path userFiles = Files.createDirectories(temp.resolve("user-files/alice"));
        Files.writeString(userFiles.resolve("report.txt"), "USER_ARTIFACT");
        AtomicInteger delivered = new AtomicInteger();
        try (HarnessAgent agent =
                builder(workspace, model(messages -> done()))
                        .toolFilesystem(userFilesystem(userFiles.getParent()))
                        .artifactDeliveryTarget(
                                (rc, request) -> {
                                    assertEquals("alice", rc.getUserId());
                                    assertEquals(
                                            "USER_ARTIFACT",
                                            new String(request.content(), StandardCharsets.UTF_8));
                                    delivered.incrementAndGet();
                                    return ArtifactDeliveryResult.success();
                                })
                        .build()) {
            success(call(agent, ALICE, "deliver_artifact", Map.of("filePath", "report.txt")));
            error(
                    call(
                            agent,
                            ALICE,
                            "deliver_artifact",
                            Map.of("filePath", workspace.resolve("report.txt").toString())));
            assertEquals(1, delivered.get());
        }
    }

    private HarnessAgent.Builder builder(Path workspace, Model model) {
        return HarnessAgent.builder()
                .name("tool-fs-test")
                .workspace(workspace)
                .abstractFilesystem(
                        new LocalFilesystem(
                                workspace, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null))
                .model(model)
                .disableShellTool()
                .disableWebTools()
                .disableMemoryHooks()
                .stateStore(new InMemoryAgentStateStore())
                .threadJournalStore(new InMemoryThreadJournalStore());
    }

    private static LocalFilesystem userFilesystem(Path root) {
        return new LocalFilesystem(
                        root,
                        LocalFsMode.ROOTED,
                        PathPolicy.empty(),
                        10,
                        rc -> {
                            String user = rc.getUserId();
                            if (user == null || !user.matches("[a-z]+"))
                                throw new SecurityException("Authenticated user required");
                            return List.of(user);
                        })
                .namespaceBoundary(true);
    }

    private static RuntimeContext caller(String user) {
        return RuntimeContext.builder().userId(user).sessionId("session-" + user).build();
    }

    private static SubagentDeclaration worker(String name, WorkspaceMode mode) {
        return SubagentDeclaration.builder()
                .name(name)
                .description("File worker")
                .workspaceMode(mode)
                .inlineAgentsBody("Read and write user files.")
                .build();
    }

    private static ToolUseBlock use(String name, Map<String, Object> input) {
        return ToolUseBlock.builder()
                .id("call-" + UUID.randomUUID())
                .name(name)
                .input(input)
                .build();
    }

    private static ToolResultBlock call(
            HarnessAgent agent, RuntimeContext rc, String name, Map<String, Object> input) {
        return agent.getToolkit()
                .callTools(List.of(use(name, input)), null, null, rc)
                .block(Duration.ofSeconds(5))
                .get(0);
    }

    private static String text(ToolResultBlock block) {
        return block.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining());
    }

    private static String toolText(List<Msg> messages) {
        return messages.stream()
                .flatMap(m -> m.getContent().stream())
                .filter(ToolResultBlock.class::isInstance)
                .map(ToolResultBlock.class::cast)
                .map(HarnessAgentToolFilesystemTest::text)
                .collect(Collectors.joining("\n"));
    }

    private static void success(ToolResultBlock result) {
        assertNotEquals(ToolResultState.ERROR, result.getState(), text(result));
    }

    private static void error(ToolResultBlock result) {
        assertEquals(ToolResultState.ERROR, result.getState(), text(result));
    }

    private static List<ContentBlock> done() {
        return List.of(TextBlock.builder().text("done").build());
    }

    private static Model model(Function<List<Msg>, List<ContentBlock>> response) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("tool-fs-model");
        when(model.stream(anyList(), any(), any()))
                .thenAnswer(
                        inv ->
                                Flux.just(
                                        ChatResponse.builder()
                                                .content(response.apply(inv.getArgument(0)))
                                                .build()));
        return model;
    }

    public static class LargeOutputTool {
        @Tool(name = "large_output", description = "Produce a large test result")
        public ToolResultBlock output() {
            return ToolResultBlock.text(LARGE_RESULT);
        }
    }
}
