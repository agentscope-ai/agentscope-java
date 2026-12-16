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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.context.ContextRenderer;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.AgentFilesystemProfile;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.middleware.PlanModeMiddleware;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/** End-to-end wiring of the agent-facing workspace filesystem and the internal metadata router. */
class HarnessAgentFilesystemProfileTest {

    @TempDir Path workspace;

    @Test
    void shellProfileSharesThePrimaryBackendWithShellAndKeepsMetadataRouted() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("meta-store"));
        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(primary)
                        .filesystemRoute("memory/", new LocalFilesystem(store, true, 10))
                        .filesystemRoute("MEMORY.md", new LocalFilesystem(store, true, 10))
                        .build();

        assertSame(primary, agent.workspaceFilesystem());
        AbstractFilesystem platformFs = agent.getWorkspaceManager().getFilesystem();
        assertInstanceOf(CompositeFilesystem.class, platformFs);
        assertFalse(platformFs == agent.workspaceFilesystem());

        // Internal memory services still reach the routed metadata store.
        agent.getWorkspaceManager()
                .writeUtf8WorkspaceRelative(RuntimeContext.empty(), "memory/note.md", "note");
        new io.agentscope.harness.agent.tool.MemorySaveTool(agent.getWorkspaceManager())
                .memorySave(RuntimeContext.empty(), "- [user] likes tea");
        try (var paths = Files.walk(store)) {
            assertTrue(
                    paths.anyMatch(p -> p.getFileName().toString().equals("note.md")),
                    "store files: " + java.util.Arrays.toString(store.toFile().list()));
        }
        assertTrue(
                Files.exists(store.resolve("MEMORY.md")),
                "memory_save must still reach the internal metadata route");
    }

    @Test
    void virtualProfileKeepsTheRoutedFilesystemAsTheAgentFilesystem() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("meta-store"));

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .filesystemRoute("memory/", new LocalFilesystem(store, true, 10))
                        .build();

        AbstractFilesystem platformFs = agent.getWorkspaceManager().getFilesystem();
        assertInstanceOf(CompositeFilesystem.class, platformFs);
        assertSame(platformFs, agent.workspaceFilesystem());

        Files.writeString(store.resolve("virtual.md"), "virtual route content");
        for (String spelling : List.of("memory/virtual.md", "./memory/virtual.md")) {
            assertEquals(
                    "virtual route content",
                    agent.workspaceFilesystem()
                            .read(RuntimeContext.empty(), spelling, 0, 100)
                            .fileData()
                            .content());
        }
    }

    @Test
    void shellProfileListsTheWorkspaceRootInsteadOfTheContainerRoot() throws Exception {
        RecordingSandboxFilesystem primary = new RecordingSandboxFilesystem("sandbox-test");
        Path store = Files.createDirectories(workspace.resolve("meta-store"));

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(primary)
                        .filesystemRoute("memory/", new LocalFilesystem(store, true, 10))
                        .build();

        assertSame(primary, agent.workspaceFilesystem());
        assertInstanceOf(
                RoutedSandboxFilesystem.class, agent.getWorkspaceManager().getFilesystem());

        // The file tool passes the exact path to workspaceFs — the real sandbox, never the
        // metadata composite whose root branch would list the container root.
        String passed = agent.pathNormalizer().normalize("/workspace");
        assertEquals("/workspace", passed, "shell workspace profile must not rewrite paths");
        primary.ls(RuntimeContext.empty(), passed);
        List<String> listings =
                primary.commands.stream().filter(c -> c.contains("for f in")).toList();
        assertEquals(1, listings.size(), primary.commands.toString());
        String command = listings.get(0);
        assertTrue(command.contains("'/workspace'/*"), command);
        assertFalse(command.contains("'/'/*"), command);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localOverlayKeepsProjectShellAndFileViewWithRoutes(boolean shared, @TempDir Path project)
            throws Exception {
        Path store = Files.createDirectories(workspace.resolve("metadata"));
        Files.writeString(project.resolve("README.md"), "project version");
        RuntimeContext rc = RuntimeContext.builder().userId("alice").sessionId("test").build();
        rc.setAgentState(AgentState.builder().build());
        Path fileRoot = shared ? workspace : workspace.resolve("alice");
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("overlay-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .filesystem(
                                new LocalFilesystemSpec()
                                        .project(project)
                                        .sharedLocalWorkspace(shared))
                        .filesystemRoute("memory/", new LocalFilesystem(store, true, 10))
                        .build()) {
            assertEquals(
                    ToolResultState.SUCCESS,
                    invoke(
                                    agent,
                                    rc,
                                    "edit_file",
                                    Map.of(
                                            "path",
                                            "README.md",
                                            "old_string",
                                            "project version",
                                            "new_string",
                                            "workspace version"))
                            .getState());
            assertEquals("workspace version", Files.readString(fileRoot.resolve("README.md")));
            String command =
                    System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                            ? "type README.md"
                            : "cat README.md";
            String output =
                    AgentFsProbeSupport.text(
                            invoke(agent, rc, ShellExecuteTool.NAME, Map.of("command", command)));
            assertTrue(output.contains("project version"), output);
            assertFalse(output.contains("workspace version"), output);

            String prompt = workspacePrompt(agent, rc);
            assertTrue(prompt.contains("Shell commands start in the project directory"), prompt);
            assertTrue(
                    prompt.contains("Workspace (file-tool working directory): " + fileRoot + "\n"),
                    prompt);
            assertTrue(prompt.contains("Path access policy: ROOTED"), prompt);
            assertFalse(prompt.contains("Distributed workspace template root"), prompt);
            assertFalse(prompt.contains("use the same paths in both"), prompt);
        }
    }

    @Test
    void routedPlanAndKnowledgeAreReadableThroughRegisteredSemanticTools(@TempDir Path store)
            throws Exception {
        Path planStore = Files.createDirectories(store.resolve("plan"));
        Path knowledgeStore = Files.createDirectories(store.resolve("knowledge"));
        Files.writeString(knowledgeStore.resolve("spec.md"), "routed specification");
        Files.writeString(knowledgeStore.resolve("long.md"), "x".repeat(4_000) + "tail");
        Path templates = Files.createDirectories(workspace.resolve("knowledge"));
        Files.writeString(templates.resolve("template.md"), "host template");
        Files.writeString(store.resolve("private.md"), "not a knowledge file");
        RuntimeContext rc = RuntimeContext.builder().userId("alice").sessionId("test").build();
        rc.setAgentState(AgentState.builder().build());
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("routes-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .filesystemRoute("plans/", new LocalFilesystem(planStore, true, 10))
                        .filesystemRoute(
                                "knowledge/", new LocalFilesystem(knowledgeStore, true, 10))
                        .enablePlanMode()
                        .build()) {
            invoke(agent, rc, "plan_write", Map.of("content", "routed plan"));
            assertEquals("routed plan", Files.readString(planStore.resolve("PLAN.md")));
            assertEquals(
                    "routed plan",
                    AgentFsProbeSupport.text(invoke(agent, rc, "plan_read", Map.of())));
            assertEquals(
                    "routed specification",
                    AgentFsProbeSupport.text(
                            invoke(
                                    agent,
                                    rc,
                                    "knowledge_read",
                                    Map.of("path", "knowledge/spec.md"))));
            assertEquals(
                    "host template",
                    AgentFsProbeSupport.text(
                            invoke(
                                    agent,
                                    rc,
                                    "knowledge_read",
                                    Map.of("path", "knowledge/template.md"))));
            assertTrue(
                    AgentFsProbeSupport.text(
                                    invoke(
                                            agent,
                                            rc,
                                            "knowledge_read",
                                            Map.of("path", "knowledge/long.md")))
                            .endsWith("[nextOffset=4000]"));
            assertEquals(
                    "tail",
                    AgentFsProbeSupport.text(
                            invoke(
                                    agent,
                                    rc,
                                    "knowledge_read",
                                    Map.of("path", "knowledge/long.md", "offset", 4_000))));
            for (String path : List.of("plans/PLAN.md", "knowledge/spec.md")) {
                assertEquals(
                        ToolResultState.ERROR,
                        invoke(agent, rc, "read_file", Map.of("path", path)).getState());
            }
            assertEquals(
                    ToolResultState.ERROR,
                    invoke(agent, rc, "knowledge_read", Map.of("path", "knowledge/../private.md"))
                            .getState());
            String prompt = workspacePrompt(agent, rc);
            var middleware =
                    agent.getDelegate().getMiddlewares().stream()
                            .filter(PlanModeMiddleware.class::isInstance)
                            .map(PlanModeMiddleware.class::cast)
                            .findFirst()
                            .orElseThrow();
            middleware.onSystemPrompt(agent.getDelegate(), rc, "").block();
            String planPrompt =
                    ContextRenderer.render(rc.get(WorkspaceContextMaterials.class).items());
            assertTrue(
                    prompt.contains("knowledge_read")
                            && prompt.contains(Path.of("knowledge", "spec.md").toString()),
                    prompt);
            assertTrue(planPrompt.contains("Use plan_read"), planPrompt);
            assertFalse(planPrompt.contains("plans/PLAN.md"), planPrompt);
        }
    }

    private static String workspacePrompt(HarnessAgent agent, RuntimeContext rc) {
        var middleware =
                agent.getDelegate().getMiddlewares().stream()
                        .filter(WorkspaceContextMiddleware.class::isInstance)
                        .map(WorkspaceContextMiddleware.class::cast)
                        .findFirst()
                        .orElseThrow();
        middleware.onSystemPrompt(agent.getDelegate(), rc, "").block();
        return ContextRenderer.render(rc.get(WorkspaceContextMaterials.class).items());
    }

    private static ToolResultBlock invoke(
            HarnessAgent agent, RuntimeContext rc, String name, Map<String, Object> input) {
        return agent.getDelegate()
                .getToolkit()
                .getTool(name)
                .callAsync(
                        ToolCallParam.builder()
                                .runtimeContext(rc)
                                .agent(agent.getDelegate())
                                .toolUseBlock(
                                        ToolUseBlock.builder()
                                                .id(name)
                                                .name(name)
                                                .input(input)
                                                .build())
                                .input(input)
                                .build())
                .block(Duration.ofSeconds(10));
    }

    @Test
    void explicitProfilePropagatesToGeneralPurposeAndDeclaredSubagents(@TempDir Path project)
            throws Exception {
        Path store = Files.createDirectories(workspace.resolve("meta-store"));
        HarnessAgent.Builder parent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec().project(project))
                        .filesystemRoute("memory/", new LocalFilesystem(store, true, 10))
                        .agentFilesystemProfile(AgentFilesystemProfile.VIRTUAL_ROUTED)
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("worker")
                                        .description("worker")
                                        .build())
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("shared-worker")
                                        .description("shared worker")
                                        .workspaceMode(WorkspaceMode.SHARED)
                                        .build());

        try (HarnessAgent built = parent.build()) {
            var manager = built.getSubagentAgentManager(RuntimeContext.empty());
            for (String name : List.of("general-purpose", "worker", "shared-worker")) {
                try (HarnessAgent child =
                        (HarnessAgent) manager.createAgent(name, RuntimeContext.empty())) {
                    assertInstanceOf(
                            CompositeFilesystem.class,
                            child.workspaceFilesystem(),
                            name + " must inherit the explicit virtual profile");
                    assertFalse(
                            toolNames(child).contains(ShellExecuteTool.NAME),
                            name + " must not register a shell under VIRTUAL_ROUTED");
                }
            }
        }
    }

    private static List<String> toolNames(HarnessAgent agent) {
        return agent.getDelegate().getToolkit().getToolSchemas().stream()
                .map(schema -> schema.getName())
                .toList();
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "stub-id",
                                        List.of(TextBlock.builder().text("ok").build()),
                                        null,
                                        Map.of(),
                                        "stop")));
        return model;
    }

    private static final class RecordingSandboxFilesystem extends BaseSandboxFilesystem {

        private final String id;
        private final List<String> commands = new ArrayList<>();

        private RecordingSandboxFilesystem(String id) {
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            commands.add(command);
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
}
