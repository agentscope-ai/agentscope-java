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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
import io.agentscope.harness.agent.example.support.InMemorySandboxFilesystemSpec;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.AgentFilesystemProfile;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.middleware.PlanModeMiddleware;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import java.io.File;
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
                        .enableLongTermMemory()
                        .build();

        assertSame(primary, agent.workspaceFilesystem());
        AbstractFilesystem platformFs = agent.getWorkspaceManager().getFilesystem();
        assertInstanceOf(CompositeFilesystem.class, platformFs);
        assertFalse(platformFs == agent.workspaceFilesystem());

        // Internal memory services still reach the routed metadata store.
        agent.getWorkspaceManager()
                .writeUtf8WorkspaceRelative(RuntimeContext.empty(), "memory/note.md", "note");
        ToolResultBlock saved =
                invoke(
                        agent,
                        RuntimeContext.empty(),
                        "memory_save",
                        Map.of("content", "- [user] likes tea"));
        assertEquals(ToolResultState.SUCCESS, saved.getState());
        assertFalse(AgentFsProbeSupport.text(saved).contains("MEMORY.md"));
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shellPlanToolsPreferPlanReadWithOrWithoutARoute(boolean routed, @TempDir Path store)
            throws Exception {
        RuntimeContext rc = RuntimeContext.builder().userId("alice").sessionId("test").build();
        rc.setAgentState(AgentState.builder().build());
        var builder =
                HarnessAgent.builder()
                        .name("routes-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .planFileDirectory(routed ? "design-docs" : "plans")
                        .enablePlanMode();
        Path planStore = routed ? store : workspace.resolve("plans");
        if (routed) {
            builder.filesystemRoute("design-docs", new LocalFilesystem(store, true, 10));
        }
        try (HarnessAgent agent = builder.build()) {
            String entered = AgentFsProbeSupport.text(invoke(agent, rc, "plan_enter", Map.of()));
            assertTrue(entered.contains("plan_write"), entered);
            assertFalse(entered.contains("PLAN.md"), entered);
            String saved =
                    AgentFsProbeSupport.text(
                            invoke(agent, rc, "plan_write", Map.of("content", "plan body")));
            assertTrue(saved.contains("plan_read"), saved);
            assertFalse(saved.contains("PLAN.md"), saved);
            assertEquals("plan body", Files.readString(planStore.resolve("PLAN.md")));
            assertEquals(
                    "plan body",
                    AgentFsProbeSupport.text(invoke(agent, rc, "plan_read", Map.of())));
            String planPath = routed ? "design-docs/PLAN.md" : "plans/PLAN.md";
            var read = invoke(agent, rc, "read_file", Map.of("path", planPath));
            if (routed) {
                assertEquals(ToolResultState.ERROR, read.getState());
            } else {
                assertEquals("plan body", AgentFsProbeSupport.text(read));
                String command =
                        File.separatorChar == '\\' ? "type plans\\PLAN.md" : "cat " + planPath;
                var shellResult =
                        invoke(agent, rc, ShellExecuteTool.NAME, Map.of("command", command));
                assertTrue(AgentFsProbeSupport.text(shellResult).contains("plan body"));
            }
            var middleware =
                    agent.getDelegate().getMiddlewares().stream()
                            .filter(PlanModeMiddleware.class::isInstance)
                            .map(PlanModeMiddleware.class::cast)
                            .findFirst()
                            .orElseThrow();
            middleware.onSystemPrompt(agent.getDelegate(), rc, "").block();
            String activePrompt =
                    ContextRenderer.render(rc.get(WorkspaceContextMaterials.class).items());
            assertTrue(activePrompt.contains("Use plan_read"), activePrompt);
            assertFalse(activePrompt.contains("PLAN.md"), activePrompt);
            rc.getAgentState().getPlanModeContext().setPlanActive(false);
            middleware.onSystemPrompt(agent.getDelegate(), rc, "").block();
            String buildPrompt =
                    ContextRenderer.render(rc.get(WorkspaceContextMaterials.class).items());
            assertTrue(buildPrompt.contains("Use plan_read"), buildPrompt);
            assertFalse(buildPrompt.contains("PLAN.md"), buildPrompt);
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

    @Test
    void localShellKnowledgeIsReadOnDemand(@TempDir Path project) throws Exception {
        Path knowledge = Files.createDirectories(project.resolve("knowledge"));
        Files.writeString(knowledge.resolve("KNOWLEDGE.md"), "workspace overview");
        Files.writeString(knowledge.resolve("spec.md"), "workspace reference");
        Path hostTemplates = Files.createDirectories(workspace.resolve("knowledge"));
        Files.writeString(hostTemplates.resolve("host-only.md"), "not in Alice's view");
        RuntimeContext rc = RuntimeContext.builder().userId("alice").build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("knowledge-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec().project(project))
                        .build()) {
            String path = Path.of("knowledge", "spec.md").toString();
            String prompt = workspacePrompt(agent, rc);
            assertTrue(prompt.contains("knowledge/KNOWLEDGE.md"), prompt);
            assertTrue(prompt.contains("read_file"), prompt);
            assertFalse(prompt.contains("workspace overview"), prompt);
            assertFalse(prompt.contains("spec.md"), prompt);
            assertFalse(prompt.contains("host-only.md"), prompt);
            assertFalse(toolNames(agent).contains("knowledge_read"));
            assertEquals(
                    "workspace reference",
                    AgentFsProbeSupport.text(invoke(agent, rc, "read_file", Map.of("path", path))));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sandboxKnowledgeIsNotReadUntilTheFileToolIsCalled(boolean projected) throws Exception {
        Path templates = Files.createDirectories(workspace.resolve("knowledge"));
        Files.writeString(templates.resolve("KNOWLEDGE.md"), "host summary");
        Files.writeString(templates.resolve("spec.md"), "host template");
        RuntimeContext rc = RuntimeContext.empty();
        String path = "knowledge/spec.md";
        AbstractSandboxFilesystem primary = mock(AbstractSandboxFilesystem.class);
        when(primary.readSnapshot(any())).thenCallRealMethod();
        when(primary.read(any(), anyString(), anyInt(), anyInt()))
                .thenReturn(ReadResult.fail("Not in sandbox"));
        when(primary.read(rc, path, 0, 0))
                .thenReturn(
                        projected
                                ? ReadResult.success(new FileData("sandbox copy", "utf-8"))
                                : ReadResult.fail("Not in sandbox"));
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("sandbox-knowledge-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(primary)
                        .build()) {
            String prompt = workspacePrompt(agent, rc);
            verify(primary, never()).read(any(), startsWith("knowledge/"), anyInt(), anyInt());
            verify(primary, never()).glob(any(), anyString(), anyString());
            assertTrue(prompt.contains("knowledge/KNOWLEDGE.md"), prompt);
            assertFalse(prompt.contains("host summary"), prompt);
            assertFalse(prompt.contains("spec.md"), prompt);
            assertFalse(prompt.contains("host template"), prompt);
            ToolResultBlock result = invoke(agent, rc, "read_file", Map.of("path", path));
            if (projected) {
                assertEquals("sandbox copy", AgentFsProbeSupport.text(result));
            } else {
                assertEquals(ToolResultState.ERROR, result.getState());
            }
        }
    }

    @Test
    void modelPreparationUsesHostTemplatesAndPersistentRoutesWithoutACallSandbox(
            @TempDir Path store) throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "host project rules");
        Files.writeString(workspace.resolve("reference.md"), "host reference material");
        Files.writeString(store.resolve("MEMORY.md"), "routed memory material");
        var siblingSandbox = mock(Sandbox.class);
        Model model = stubModel();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("unbound-prompt-test")
                        .model(model)
                        .workspace(workspace)
                        .filesystem(new InMemorySandboxFilesystemSpec())
                        .filesystemRoute("MEMORY.md", new LocalFilesystem(store, true, 10))
                        .additionalContextFile("reference.md")
                        .enableLongTermMemory()
                        .disableMemoryHooks()
                        .journalEnabled(false)
                        .build()) {
            assertInstanceOf(SandboxBackedFilesystem.class, agent.workspaceFilesystem())
                    .setSandbox(siblingSandbox);
            var rc = RuntimeContext.builder().sessionId("prompt-without-lease").build();
            // Exercise the real model request preparation without calling the lifecycle wrapper.
            agent.getDelegate().call("Hello @./sandbox-only.txt", rc).block(Duration.ofSeconds(10));

            verifyNoInteractions(siblingSandbox);
            verify(model).stream(
                    argThat(
                            messages -> {
                                String text =
                                        messages.stream()
                                                .map(msg -> msg.getTextContent())
                                                .collect(java.util.stream.Collectors.joining("\n"));
                                return text.contains("host project rules")
                                        && text.contains("host reference material")
                                        && text.contains("routed memory material")
                                        && text.contains("knowledge/KNOWLEDGE.md");
                            }),
                    any(),
                    any());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "knowledge",
                "/knowledge/",
                "./knowledge/reference/",
                ".\\knowledge\\",
                "notes/",
                "large_tool_results/",
                "memory-stores",
                "memory/../notes/",
                "MEMORY.md/"
            })
    void shellProfileRejectsRoutesOutsideTheAllowlist(String route) {
        var builder =
                HarnessAgent.builder()
                        .name("knowledge-route-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .filesystemRoute(route, new LocalFilesystem(workspace));
        var error = assertThrows(IllegalArgumentException.class, builder::build);
        assertTrue(error.getMessage().contains(route));
        assertTrue(error.getMessage().contains("actual workspace"));
        assertTrue(error.getMessage().contains("VIRTUAL_ROUTED (no shell tool)"));
    }

    @Test
    void shellProfileAcceptsFrameworkRoutesAndTheirAliases() {
        var builder =
                HarnessAgent.builder()
                        .name("framework-route-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace));
        var store = new LocalFilesystem(workspace, true, 10);
        for (String route :
                List.of(
                        "./MEMORY.md",
                        "/AGENTS.md",
                        "tools.json",
                        "/./memory/archive/",
                        "plans/",
                        "agents/",
                        "skills/",
                        "subagents/",
                        ".agentscope/bus")) {
            builder.filesystemRoute(route, store);
        }
        try (HarnessAgent agent = builder.build()) {
            assertTrue(toolNames(agent).contains(ShellExecuteTool.NAME));
        }
    }

    @Test
    void bareMemoryDirectoryRouteFindsWrittenLedgers(@TempDir Path store) throws Exception {
        // Exercise Windows path separators in a positive case, not just in the rejection tests.
        String route = File.separatorChar == '\\' ? ".\\memory" : "/./memory";
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("routed-memory-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .filesystemRoute(route, new LocalFilesystem(store, true, 10))
                        .enableLongTermMemory()
                        .disableMemoryHooks()
                        .build()) {
            RuntimeContext rc = RuntimeContext.empty();
            var saved =
                    invoke(agent, rc, "memory_save", Map.of("content", "- [user] likes oolong"));
            assertEquals(ToolResultState.SUCCESS, saved.getState());
            var found = invoke(agent, rc, "memory_search", Map.of("query", "oolong"));
            assertTrue(
                    AgentFsProbeSupport.text(found).contains("memory/"),
                    AgentFsProbeSupport.text(found));
        }
    }

    @Test
    void unroutedMemorySaveDoesNotAdvertiseItsWorkspacePath() {
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("local-memory-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .enableLongTermMemory()
                        .disableMemoryHooks()
                        .build()) {
            RuntimeContext rc = RuntimeContext.empty();
            var saved =
                    invoke(agent, rc, "memory_save", Map.of("content", "- [user] likes oolong"));
            assertEquals(ToolResultState.SUCCESS, saved.getState());
            assertFalse(AgentFsProbeSupport.text(saved).contains("MEMORY.md"));
            String command = File.separatorChar == '\\' ? "type MEMORY.md" : "cat MEMORY.md";
            var shell = invoke(agent, rc, ShellExecuteTool.NAME, Map.of("command", command));
            assertTrue(AgentFsProbeSupport.text(shell).contains("likes oolong"));
            var missing = invoke(agent, rc, "memory_search", Map.of("query", "unmatched phrase"));
            assertFalse(AgentFsProbeSupport.text(missing).contains("MEMORY.md"));
        }
    }

    @Test
    void virtualProfileStillReadsRoutedKnowledge(@TempDir Path store) throws Exception {
        Files.writeString(store.resolve("spec.md"), "routed reference");
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("virtual-knowledge-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .agentFilesystemProfile(AgentFilesystemProfile.VIRTUAL_ROUTED)
                        .filesystemRoute("knowledge/", new LocalFilesystem(store, true, 10))
                        .build()) {
            assertFalse(toolNames(agent).contains(ShellExecuteTool.NAME));
            assertEquals(
                    "routed reference",
                    AgentFsProbeSupport.text(
                            invoke(
                                    agent,
                                    RuntimeContext.empty(),
                                    "read_file",
                                    Map.of("path", "knowledge/spec.md"))));
        }
    }

    @Test
    void directHostShellFileToolDoesNotStripSandboxPrefix() {
        RuntimeContext rc = RuntimeContext.empty();
        String path = "/workspace/a.txt";
        LocalFilesystemWithShell primary = mock(LocalFilesystemWithShell.class);
        when(primary.read(rc, path, 0, 0))
                .thenReturn(ReadResult.success(new FileData("host file", "utf-8")));

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("host-path-test")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(primary)
                        .build()) {
            assertEquals(
                    "host file",
                    AgentFsProbeSupport.text(invoke(agent, rc, "read_file", Map.of("path", path))));
        }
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
