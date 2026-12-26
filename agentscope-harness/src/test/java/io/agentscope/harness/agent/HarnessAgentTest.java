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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.shutdown.GracefulShutdownMiddleware;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.core.tool.search.ToolSearchMiddleware;
import io.agentscope.core.tool.search.ToolSearchResult;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryResult;
import io.agentscope.harness.agent.context.ContextBlock;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextSelectionPolicy;
import io.agentscope.harness.agent.context.ContextSource;
import io.agentscope.harness.agent.context.ContextSources;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.TaskContextOptions;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.example.support.InMemorySandboxClient;
import io.agentscope.harness.agent.example.support.InMemorySandboxFilesystemSpec;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.middleware.AgentTraceMiddleware;
import io.agentscope.harness.agent.middleware.RepeatedFailureGuard;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.subagent.AgentSpecLoader;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.workspace.WorkspaceConstants;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Tests for {@link HarnessAgent} workspace wiring: {@code AGENTS.md} context and subagent
 * discovery ({@code subagents/*.md}).
 */
@HarnessQuiescence
class HarnessAgentTest {

    @TempDir Path workspace;

    @AfterEach
    void cleanupTempDir() {
        if (workspace != null && Files.exists(workspace)) {
            try (var files = Files.walk(workspace)) {
                files.sorted(Comparator.reverseOrder())
                        .filter(p -> !p.equals(workspace))
                        .forEach(
                                p -> {
                                    try {
                                        Files.deleteIfExists(p);
                                    } catch (IOException ignored) {
                                    }
                                });
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    void workspaceAgentsMd_readableViaWorkspaceManager() throws Exception {
        Files.createDirectories(workspace);
        String marker = "persona-marker-unique-agents-md-42";
        Files.writeString(
                workspace.resolve(WorkspaceConstants.AGENTS_MD), "# Test\n" + marker + "\n");

        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        assertTrue(
                agent.getWorkspaceManager().readAgentsMd(RuntimeContext.empty()).contains(marker));
    }

    @Test
    void longTermMemoryIsOffByDefaultButThreadToolsRemain() throws Exception {
        Files.createDirectories(workspace);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("memory_search"));
        assertFalse(toolNames.contains("memory_get"));
        assertFalse(toolNames.contains("memory_save"));
        // The native Thread journal is independent of long-term memory.
        assertTrue(toolNames.contains("thread_search"));

        WorkspaceContextMiddleware mw =
                agent.getDelegate().getMiddlewares().stream()
                        .filter(WorkspaceContextMiddleware.class::isInstance)
                        .map(WorkspaceContextMiddleware.class::cast)
                        .findFirst()
                        .orElseThrow();
        mw.onSystemPrompt(null, RuntimeContext.empty(), "BASE\n").block();
        assertTrue(mw.isDisableMemoryTools());
        assertTrue(mw.isDisableMemoryHooks());
    }

    @Test
    void enableLongTermMemory_registersMemoryToolsAndGuidance() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("MEMORY.md"), "enabled memory marker xyz");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .enableLongTermMemory()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertTrue(toolNames.contains("memory_search"));
        assertTrue(toolNames.contains("memory_get"));
        assertTrue(toolNames.contains("memory_save"));
        assertTrue(toolNames.contains("thread_search"));

        WorkspaceContextMiddleware mw =
                agent.getDelegate().getMiddlewares().stream()
                        .filter(WorkspaceContextMiddleware.class::isInstance)
                        .map(WorkspaceContextMiddleware.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertFalse(mw.isDisableMemoryTools());
        assertFalse(mw.isDisableMemoryHooks());
        RuntimeContext rc = RuntimeContext.empty();
        mw.onSystemPrompt(null, rc, "BASE\n").block();
        var materials = rc.get(io.agentscope.harness.agent.context.WorkspaceContextMaterials.class);
        assertNotNull(materials);
        assertTrue(
                materials.items().stream()
                        .anyMatch(item -> item.content().contains("## Memory Recall")));
        assertTrue(
                materials.items().stream()
                        .anyMatch(item -> item.content().contains("enabled memory marker xyz")));
    }

    @Test
    void memoryConfigAloneAlsoEnablesLongTermMemory() throws Exception {
        Files.createDirectories(workspace);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .memory(MemoryConfig.defaults())
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertTrue(toolNames.contains("memory_search"));
        assertTrue(toolNames.contains("memory_get"));
        assertTrue(toolNames.contains("memory_save"));
    }

    @Test
    void disableMemoryTools_omitsHarnessMemoryAndSessionTools() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableMemoryTools()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("memory_search"));
        assertFalse(toolNames.contains("memory_get"));
        assertFalse(toolNames.contains("thread_search"));
    }

    @Test
    void disableMemoryToolsAndHooks_omitMemoryGuidanceFromSystemPrompt() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("MEMORY.md"), "secret memory marker xyz");
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .enableLongTermMemory()
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .build();

        WorkspaceContextMiddleware mw =
                agent.getDelegate().getMiddlewares().stream()
                        .filter(WorkspaceContextMiddleware.class::isInstance)
                        .map(WorkspaceContextMiddleware.class::cast)
                        .findFirst()
                        .orElseThrow();
        String prompt = mw.onSystemPrompt(null, RuntimeContext.empty(), "BASE\n").block();
        assertNotNull(prompt);
        assertFalse(prompt.contains("## Memory Recall"));
        assertFalse(prompt.contains("## Memory Persistence"));
        assertFalse(prompt.contains("<memory_context>"));
        assertFalse(prompt.contains("secret memory marker xyz"));
        assertTrue(mw.isDisableMemoryTools());
        assertTrue(mw.isDisableMemoryHooks());
    }

    @Test
    void clearStateCache_delegatesTargetedSessionToReActAgent() throws Exception {
        Files.createDirectories(workspace);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .journalEnabled(false)
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build()) {
            ReActAgent delegate = agent.getDelegate();
            AgentState target = delegate.getAgentState("u1", "sessA");
            AgentState other = delegate.getAgentState("u1", "sessB");

            agent.clearStateCache(RuntimeContext.builder().userId("u1").sessionId("sessA").build());

            assertNotSame(target, delegate.getAgentState("u1", "sessA"));
            assertSame(other, delegate.getAgentState("u1", "sessB"));
        }
    }

    @Test
    void replacePermissionContext_delegatesTargetedSessionToReActAgent() throws Exception {
        Files.createDirectories(workspace);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build()) {
            PermissionContextState replacement =
                    PermissionContextState.builder()
                            .addDenyRule(
                                    "blocked_tool",
                                    new PermissionRule(
                                            "blocked_tool",
                                            null,
                                            PermissionBehavior.DENY,
                                            "role-policy"))
                            .build();

            agent.replacePermissionContext("u1", "sessA", replacement);

            ReActAgent delegate = agent.getDelegate();
            assertEquals(replacement, delegate.getAgentState("u1", "sessA").getPermissionContext());
            assertTrue(
                    delegate.getAgentState("u2", "sessA").getPermissionContext().isTrivial(),
                    "replacing one user's session must not alter another user's session");
        }
    }

    @Test
    void disableFilesystemTools_omitsFileTools() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableFilesystemTools()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("read_file"));
        assertFalse(toolNames.contains("list_files"));
    }

    @Test
    void disableWebTools_omitsOptionalWebTools() throws Exception {
        Files.createDirectories(workspace);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableWebTools()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("web_search"));
        assertFalse(toolNames.contains("web_fetch"));
    }

    @Test
    void webHttpClient_injectsCustomClient() throws Exception {
        Files.createDirectories(workspace);
        HttpClient custom =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .webHttpClient(custom)
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertTrue(toolNames.contains("web_search"));
        assertTrue(toolNames.contains("web_fetch"));
    }

    @Test
    void artifactDeliveryTarget_registersDeliverTool() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .artifactDeliveryTarget((rc, request) -> ArtifactDeliveryResult.success())
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertTrue(toolNames.contains("deliver_artifact"));
    }

    @Test
    void disableFilesystemTools_withArtifactDeliveryTarget_omitsDeliverTool() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableFilesystemTools()
                        .artifactDeliveryTarget((rc, request) -> ArtifactDeliveryResult.success())
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("deliver_artifact"));
    }

    @Test
    void sandboxWithArtifactDeliveryTarget_promptNamesDeliverTool() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# Test\n");
        InMemorySandboxFilesystemSpec spec = new InMemorySandboxFilesystemSpec();
        Model model = stubModel("assistant-done");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .filesystem(spec)
                        .threadJournalStore(
                                new WorkspaceThreadJournalStore(
                                        new LocalFilesystem(workspace.resolve("journal"))))
                        .artifactDeliveryTarget((rc, request) -> ArtifactDeliveryResult.success())
                        .build();

        agent.call(userText("hi"), RuntimeContext.builder().sessionId("s1").build()).block();

        String combined = capturedPrompt(model);
        assertTrue(combined.contains("Sandbox root: /workspace"), () -> combined);
        assertTrue(combined.contains("call deliver_artifact"), () -> combined);
    }

    @Test
    void sandboxWithArtifactDeliveryTargetAndDisabledFilesystemTools_promptOmitsDeliverTool()
            throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# Test\n");
        InMemorySandboxFilesystemSpec spec = new InMemorySandboxFilesystemSpec();
        Model model = stubModel("assistant-done");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .filesystem(spec)
                        .threadJournalStore(
                                new WorkspaceThreadJournalStore(
                                        new LocalFilesystem(workspace.resolve("journal"))))
                        .disableFilesystemTools()
                        .artifactDeliveryTarget((rc, request) -> ArtifactDeliveryResult.success())
                        .build();

        agent.call(userText("hi"), RuntimeContext.builder().sessionId("s1").build()).block();

        String combined = capturedPrompt(model);
        assertTrue(
                combined.contains("Unless your tool list includes a delivery or upload tool"),
                () -> combined);
        assertFalse(combined.contains("deliver_artifact"), () -> combined);
    }

    @Test
    void artifactDeliveryTarget_isNotPropagatedToSubagents() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# workspace\n");
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        Files.writeString(
                subagents.resolve("helper.md"),
                """
                ---
                description: Markdown child used for delivery-tool isolation regression
                ---
                You only reply OK.
                """);

        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("main")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .artifactDeliveryTarget((rc, request) -> ArtifactDeliveryResult.success());

        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        RuntimeContext parentContext =
                RuntimeContext.builder().userId("u").sessionId("parent").build();

        for (String name : List.of("general-purpose", "helper")) {
            HarnessAgent subagent =
                    (HarnessAgent)
                            entries.stream()
                                    .filter(e -> name.equals(e.name()))
                                    .findFirst()
                                    .orElseThrow()
                                    .factory()
                                    .create(parentContext);
            List<String> toolNames =
                    subagent.getDelegate().getToolkit().getToolSchemas().stream()
                            .map(ToolSchema::getName)
                            .toList();
            assertFalse(
                    toolNames.contains("deliver_artifact"),
                    name + " must not expose deliver_artifact");
        }
    }

    @Test
    void disableShellTool_omitsExecuteToolWhenShellBackend() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .disableShellTool()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("execute"));
    }

    @Test
    void disableSubagents_omitsSpawnAndTaskTools() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# w\n");
        Model model = stubModel("ok");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableSubagents()
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .toList();
        assertFalse(toolNames.contains("agent_spawn"));
        assertFalse(toolNames.contains("task_output"));
    }

    @Test
    void disableWorkspaceContext_modelStreamDoesNotIncludeAgentsMd() throws Exception {
        Files.createDirectories(workspace);
        String marker = "no-workspace-context-hook-xyz";
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), marker);

        Model model = stubModel("assistant-done");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableWorkspaceContext()
                        .build();

        agent.call(userText("hi"), RuntimeContext.builder().sessionId("s-no-ctx").build()).block();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, atLeast(1)).stream(captor.capture(), any(), any());
        String combined =
                captor.getAllValues().stream()
                        .map(HarnessAgentTest::joinAllText)
                        .collect(Collectors.joining("\n"));
        assertFalse(
                combined.contains(marker),
                "AGENTS.md should not be injected when context hook is disabled");
    }

    @Test
    void systemPromptIsSharedAcrossSessionsWhileHistoryStaysIsolated() {
        RecordingModel model = new RecordingModel();
        RuntimeContext first =
                RuntimeContext.builder().userId("u").sessionId("thread-alpha").build();
        RuntimeContext second =
                RuntimeContext.builder().userId("u").sessionId("thread-beta").build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("shared-prefix")
                        .model(model)
                        .workspace(workspace)
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableCompaction()
                        .build()) {
            agent.call(userText("first private question"), first).block(Duration.ofSeconds(20));
            agent.call(userText("second private question"), second).block(Duration.ofSeconds(20));
            agent.call(userText("continue"), first).block(Duration.ofSeconds(20));
        }

        assertEquals(3, model.inputs().size());
        Msg system = model.inputs().get(0).get(0);
        assertEquals(MsgRole.SYSTEM, system.getRole());
        assertTrue(system.getTextContent().contains("Today's date"));
        assertEquals(system.getTextContent(), model.inputs().get(1).get(0).getTextContent());
        for (List<Msg> request : model.inputs()) {
            String text = joinAllText(request);
            assertFalse(text.contains(first.getSessionId()));
            assertFalse(text.contains(second.getSessionId()));
        }
        assertFalse(joinAllText(model.inputs().get(1)).contains("first private question"));
        String resumed = joinAllText(model.inputs().get(2));
        assertTrue(resumed.contains("first private question"));
        assertFalse(resumed.contains("second private question"));
    }

    @Test
    void capsContextImagesInTheCallingUsersWorkspace(@TempDir Path project) {
        RecordingModel model = new RecordingModel();
        var alice = RuntimeContext.builder().userId("alice").sessionId("vision").build();
        var bob = RuntimeContext.builder().userId("bob").sessionId("vision").build();
        var first =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(new ImageBlock(new Base64Source("image/png", "AQ==")))
                        .build();
        var second =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(new ImageBlock(new Base64Source("image/png", "Ag==")))
                        .build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("image-cap")
                        .sysPrompt("Use images.")
                        .model(model)
                        .workspace(workspace)
                        .filesystem(
                                new LocalFilesystemSpec()
                                        .project(project)
                                        .projectWritable(true)
                                        .isolationScope(IsolationScope.USER))
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .compaction(CompactionConfig.builder().maxImages(1).build())
                        .build()) {
            agent.call(first, alice).block(Duration.ofSeconds(20));
            agent.call(second, alice).block(Duration.ofSeconds(20));

            var messages = model.inputs().get(1);
            String reminder =
                    messages.stream()
                            .filter(msg -> first.getId().equals(msg.getId()))
                            .findFirst()
                            .orElseThrow()
                            .getTextContent();
            String prefix = "large_tool_results/context-images/";
            assertTrue(reminder.contains(prefix));
            String file =
                    reminder.substring(reminder.indexOf(prefix), reminder.indexOf(".png") + 4);
            assertTrue(
                    messages.stream()
                            .filter(msg -> second.getId().equals(msg.getId()))
                            .flatMap(msg -> msg.getContent().stream())
                            .anyMatch(ImageBlock.class::isInstance));
            var filesystem = agent.getWorkspaceManager().getFilesystem();
            var saved = filesystem.downloadFiles(alice, List.of(file)).get(0);
            assertTrue(saved.isSuccess());
            assertEquals(1, saved.content().length);
            assertEquals((byte) 1, saved.content()[0]);
            assertFalse(filesystem.downloadFiles(bob, List.of(file)).get(0).isSuccess());
            assertFalse(Files.exists(project.resolve(file)));
        }
    }

    @Test
    void skillCatalogPrecedesGrowingHistoryAndChangingRuntimeState() throws IOException {
        writeWorkspaceSkill("Catalog entry");
        RecordingModel model = new RecordingModel();
        AtomicInteger buildNumber = new AtomicInteger();
        ContextSource buildStatus =
                request ->
                        Mono.just(
                                List.of(
                                        ContextBlock.runtime(
                                                "status",
                                                "Build " + buildNumber.incrementAndGet())));
        RuntimeContext context = RuntimeContext.builder().sessionId("skill-prefix").build();
        Msg firstTurn = userText("first turn");
        Msg secondTurn = userText("second turn");
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("catalog-test")
                        .sysPrompt("Help with the build.")
                        .model(model)
                        .workspace(workspace)
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableCompaction()
                        .contextSource("build", buildStatus)
                        .build()) {
            agent.call(firstTurn, context).block(Duration.ofSeconds(20));
            agent.call(secondTurn, context).block(Duration.ofSeconds(20));
            writeWorkspaceSkill("Updated catalog entry");
            agent.call(userText("third turn"), context).block(Duration.ofSeconds(20));
        }

        assertEquals(3, model.inputs().size());
        List<Msg> first = model.inputs().get(0);
        List<Msg> second = model.inputs().get(1);
        List<Msg> third = model.inputs().get(2);
        assertEquals(MsgRole.SYSTEM, first.get(0).getRole());
        assertFalse(first.get(0).getTextContent().contains("<available_skills>"));
        assertEquals(MsgRole.USER, first.get(1).getRole());
        assertTrue(
                first.get(1).getTextContent().contains("<available_skills>"),
                "the catalog should precede the conversation");
        assertTrue(first.get(1).getTextContent().contains("Catalog entry"));
        assertFalse(
                first.get(1).getTextContent().contains("Build 1"),
                "changing business state should follow the conversation");
        assertEquals(firstTurn.getId(), first.get(2).getId());
        assertEquals(firstTurn.getId(), second.get(2).getId());
        assertEquals(MsgRole.ASSISTANT, second.get(3).getRole());
        assertEquals(secondTurn.getId(), second.get(4).getId());
        assertTrue(first.get(3).getTextContent().contains("Build 1"));
        assertTrue(second.get(5).getTextContent().contains("Build 2"));
        assertTrue(second.get(0).getTextContent().contains("harness:session-state"));
        assertFalse(second.get(5).getTextContent().contains("harness:session-state"));
        assertEquals(first.get(0).getTextContent(), second.get(0).getTextContent());
        assertEquals(first.get(1).getTextContent(), second.get(1).getTextContent());
        assertEquals(first.get(0).getTextContent(), third.get(0).getTextContent());
        assertTrue(third.get(1).getTextContent().contains("Updated catalog entry"));
        assertEquals(
                second.subList(2, 5).stream().map(Msg::getId).toList(),
                third.subList(2, 5).stream().map(Msg::getId).toList(),
                "a changed catalog must not disturb the conversation prefix");
    }

    @Test
    void emptyContinuationKeepsSkillCatalogAfterAssistantHistory() throws IOException {
        writeWorkspaceSkill("Catalog entry");
        RecordingModel model = new RecordingModel();
        RuntimeContext context = RuntimeContext.builder().sessionId("skill-continuation").build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("catalog-test")
                        .sysPrompt("Help with the build.")
                        .model(model)
                        .workspace(workspace)
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableWorkspaceContext()
                        .build()) {
            agent.call(userText("start"), context).block(Duration.ofSeconds(20));
            agent.call(List.of(), context).block(Duration.ofSeconds(20));
        }

        assertEquals(2, model.inputs().size());
        List<Msg> continuation = model.inputs().get(1);
        assertEquals(
                List.of(MsgRole.SYSTEM, MsgRole.USER, MsgRole.ASSISTANT, MsgRole.USER),
                continuation.stream().map(Msg::getRole).toList());
        assertTrue(continuation.get(3).getTextContent().contains("<available_skills>"));
    }

    @Test
    void workspaceKnowledgePrecedesGrowingConversationAndChangingRuntimeState() throws IOException {
        writeWorkspaceSkill("Catalog entry");
        Path knowledgeDir = workspace.resolve(WorkspaceConstants.KNOWLEDGE_DIR);
        Files.createDirectories(knowledgeDir.resolve("a"));
        Files.writeString(knowledgeDir.resolve(WorkspaceConstants.KNOWLEDGE_MD), "Domain spec v1");
        Files.writeString(knowledgeDir.resolve("z-guide.md"), "Z guide body");
        Files.writeString(knowledgeDir.resolve("a/api.md"), "API body");
        Files.writeString(
                workspace.resolve(WorkspaceConstants.MEMORY_MD), "Remembered user preference");

        List<List<Msg>> inputs = new CopyOnWriteArrayList<>();
        AtomicInteger step = new AtomicInteger();
        Model scriptedModel =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "scripted-knowledge-model";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        inputs.add(List.copyOf(messages));
                        int n = step.getAndIncrement();
                        if (n == 0 || n == 1) {
                            String callId = "tc-" + (n + 1);
                            return Flux.just(
                                    new ChatResponse(
                                            "scripted-" + n,
                                            List.of(
                                                    ToolUseBlock.builder()
                                                            .id(callId)
                                                            .name("probe")
                                                            .input(Map.of())
                                                            .build()),
                                            null,
                                            Map.of(),
                                            "tool_use"));
                        }
                        return Flux.just(
                                new ChatResponse(
                                        "scripted-" + n,
                                        List.of(
                                                TextBlock.builder()
                                                        .text(n == 2 ? "turn1-done" : "turn2-done")
                                                        .build()),
                                        null,
                                        Map.of(),
                                        "stop"));
                    }
                };
        AgentTool probeTool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "probe";
                    }

                    @Override
                    public String getDescription() {
                        return "Probe tool";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", Map.of());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(
                                ToolResultBlock.of(
                                        param.getToolUseBlock().getId(),
                                        "probe",
                                        TextBlock.builder().text("probe-ok").build()));
                    }
                };
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(probeTool);

        AtomicInteger buildNumber = new AtomicInteger();
        ContextSource buildStatus =
                request ->
                        Mono.just(
                                List.of(
                                        ContextBlock.runtime(
                                                "status",
                                                "Build " + buildNumber.incrementAndGet())));
        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();
        RuntimeContext context = RuntimeContext.builder().sessionId("knowledge-prefix").build();
        Msg firstTurn = userText("first turn");
        Msg secondTurn = userText("second turn");

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("knowledge-prefix-test")
                        .sysPrompt("Help with the domain.")
                        .model(scriptedModel)
                        .toolkit(toolkit)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .journalEnabled(false)
                        .stateStore(stateStore)
                        .enableLongTermMemory()
                        .disableMemoryHooks()
                        .enableTaskList()
                        .disableSubagents()
                        .disableCompaction()
                        .contextSource("build", buildStatus)
                        .build()) {
            agent.call(firstTurn, context).block(Duration.ofSeconds(20));

            Files.writeString(
                    knowledgeDir.resolve(WorkspaceConstants.KNOWLEDGE_MD), "Domain spec v2");
            Files.writeString(knowledgeDir.resolve("b-extra.md"), "Extra body");
            agent.call(secondTurn, context).block(Duration.ofSeconds(20));
        }

        assertEquals(4, inputs.size());
        List<Msg> req0 = inputs.get(0);
        List<Msg> req1 = inputs.get(1);
        List<Msg> req2 = inputs.get(2);
        List<Msg> req3 = inputs.get(3);

        String stablePrefix = ((TextBlock) req0.get(0).getContent().get(0)).getText();
        assertTrue(stablePrefix.contains("Help with the domain."));
        assertFalse(stablePrefix.contains("harness:session-state"));
        assertFalse(stablePrefix.contains("Domain spec"));
        for (List<Msg> req : inputs) {
            assertEquals(MsgRole.SYSTEM, req.get(0).getRole());
            assertFalse(req.get(0).getTextContent().contains("Domain spec"));
            assertEquals(
                    1,
                    req.get(0).getMetadata().get(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS));
            assertEquals(2, req.get(0).getContent().size());
            assertEquals(stablePrefix, ((TextBlock) req.get(0).getContent().get(0)).getText());
            assertTrue(
                    ((TextBlock) req.get(0).getContent().get(1))
                            .getText()
                            .contains("harness:session-state"));
        }

        for (List<Msg> req : List.of(req0, req1, req2)) {
            assertTrue(req.get(1).getTextContent().contains("<available_skills>"));
            assertEquals(MsgRole.USER, req.get(2).getRole());
            assertEquals(
                    "workspace_knowledge",
                    req.get(2).getMetadata().get(Msg.METADATA_REMINDER_KIND));
            assertTrue(req.get(2).getTextContent().contains("Domain spec v1"));
            assertFalse(req.get(2).getTextContent().contains("Remembered user preference"));
            assertFalse(req.get(2).getTextContent().contains("Build "));
            assertEquals(firstTurn.getId(), req.get(3).getId());
        }

        // Prefix through workspace_knowledge is byte-identical across multi-step tool calls.
        for (int i = 0; i < 3; i++) {
            assertEquals(req0.get(i).getTextContent(), req1.get(i).getTextContent());
            assertEquals(req0.get(i).getTextContent(), req2.get(i).getTextContent());
        }

        String apiPath = Path.of("knowledge", "a", "api.md").toString();
        String zGuidePath = Path.of("knowledge", "z-guide.md").toString();
        String req0Knowledge = req0.get(2).getTextContent();
        assertTrue(req0Knowledge.indexOf(apiPath) >= 0);
        assertTrue(req0Knowledge.indexOf(zGuidePath) > req0Knowledge.indexOf(apiPath));

        // Verify tool_use / tool_result adjacency with no reference message interleaved.
        assertEquals(MsgRole.ASSISTANT, req2.get(4).getRole());
        assertEquals(MsgRole.TOOL, req2.get(5).getRole());
        assertEquals(MsgRole.ASSISTANT, req2.get(6).getRole());
        assertEquals(MsgRole.TOOL, req2.get(7).getRole());
        assertTrue(req2.get(8).getTextContent().contains("Build 3"));
        assertTrue(req2.get(0).getTextContent().contains("harness:session-state"));
        assertFalse(req2.get(8).getTextContent().contains("harness:session-state"));
        assertEquals(
                "workspace_materials", req2.get(9).getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertTrue(req2.get(9).getTextContent().contains("Remembered user preference"));

        // Next call immediately reflects updated knowledge without altering persisted history.
        assertEquals(req0.get(0).getTextContent(), req3.get(0).getTextContent());
        assertEquals(req0.get(1).getTextContent(), req3.get(1).getTextContent());
        String req3Knowledge = req3.get(2).getTextContent();
        assertTrue(req3Knowledge.contains("Domain spec v2"));
        String bExtraPath = Path.of("knowledge", "b-extra.md").toString();
        assertTrue(req3Knowledge.indexOf(apiPath) >= 0);
        assertTrue(req3Knowledge.indexOf(bExtraPath) > req3Knowledge.indexOf(apiPath));
        assertTrue(req3Knowledge.indexOf(zGuidePath) > req3Knowledge.indexOf(bExtraPath));

        // Conversation slice [3..8] in req2 matches [3..8] in req3 before secondTurn at index 9.
        assertEquals(
                req2.subList(3, 8).stream().map(Msg::getId).toList(),
                req3.subList(3, 8).stream().map(Msg::getId).toList());
        assertEquals(MsgRole.ASSISTANT, req3.get(8).getRole());
        assertEquals(secondTurn.getId(), req3.get(9).getId());
        assertTrue(req3.get(10).getTextContent().contains("Build 4"));
        assertTrue(req3.get(11).getTextContent().contains("Remembered user preference"));

        AgentState persisted =
                stateStore
                        .get(null, "knowledge-prefix", "agent_state", AgentState.class)
                        .orElseThrow();
        assertNotNull(persisted);
        assertFalse(
                persisted.getContext().stream()
                        .anyMatch(
                                m ->
                                        Boolean.TRUE.equals(
                                                m.getMetadata().get(Msg.METADATA_SYNTHETIC))));
    }

    @Test
    void workspaceKnowledgeIsIsolatedAcrossUsersAndRefreshesOnSessionResume() {
        InMemoryStore store = new InMemoryStore();
        RecordingModel model = new RecordingModel();
        AgentStateStore stateStore =
                mock(AgentStateStore.class, delegatesTo(new InMemoryAgentStateStore()));
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("tenant-knowledge")
                        .sysPrompt("Help with tenant docs.")
                        .model(model)
                        .workspace(workspace)
                        .filesystem(
                                new RemoteFilesystemSpec(store).isolationScope(IsolationScope.USER))
                        .journalEnabled(false)
                        .stateStore(stateStore)
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableCompaction();

        RuntimeContext aliceCtx =
                RuntimeContext.builder().userId("alice").sessionId("s-alice").build();
        RuntimeContext bobCtx = RuntimeContext.builder().userId("bob").sessionId("s-bob").build();

        try (HarnessAgent writer = builder.build()) {
            writer.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            aliceCtx, "knowledge/KNOWLEDGE.md", "ALICE_KNOWLEDGE_V1");
            writer.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(aliceCtx, "knowledge/alice-doc.md", "alice detail");
            writer.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            bobCtx, "knowledge/KNOWLEDGE.md", "BOB_KNOWLEDGE_V1");
            writer.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(bobCtx, "knowledge/bob-doc.md", "bob detail");
        }

        Msg aliceTurn1 = userText("alice turn 1");
        Msg bobTurn1 = userText("bob turn 1");
        try (HarnessAgent agent = builder.build()) {
            agent.call(aliceTurn1, aliceCtx).block(Duration.ofSeconds(20));
            agent.call(bobTurn1, bobCtx).block(Duration.ofSeconds(20));
            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            aliceCtx, "knowledge/KNOWLEDGE.md", "ALICE_KNOWLEDGE_V2");
        }

        Msg aliceTurn2 = userText("alice turn 2");
        try (HarnessAgent resumed = builder.build()) {
            resumed.call(aliceTurn2, aliceCtx).block(Duration.ofSeconds(20));
        }

        assertEquals(3, model.inputs().size());
        List<Msg> aliceReq1 = model.inputs().get(0);
        List<Msg> bobReq1 = model.inputs().get(1);
        List<Msg> aliceReq2 = model.inputs().get(2);

        String aliceK1 = aliceReq1.get(1).getTextContent();
        assertTrue(aliceK1.contains("ALICE_KNOWLEDGE_V1"));
        assertTrue(aliceK1.contains("alice-doc.md"));
        assertFalse(aliceK1.contains("BOB_KNOWLEDGE"));
        assertFalse(aliceK1.contains("bob-doc.md"));
        assertEquals(aliceTurn1.getId(), aliceReq1.get(2).getId());

        String bobK1 = bobReq1.get(1).getTextContent();
        assertTrue(bobK1.contains("BOB_KNOWLEDGE_V1"));
        assertTrue(bobK1.contains("bob-doc.md"));
        assertFalse(bobK1.contains("ALICE_KNOWLEDGE"));
        assertFalse(bobK1.contains("alice-doc.md"));
        assertEquals(bobTurn1.getId(), bobReq1.get(2).getId());

        String aliceK2 = aliceReq2.get(1).getTextContent();
        assertTrue(aliceK2.contains("ALICE_KNOWLEDGE_V2"));
        assertFalse(aliceK2.contains("ALICE_KNOWLEDGE_V1"));
        assertFalse(aliceK2.contains("BOB_KNOWLEDGE"));
        assertEquals(aliceTurn1.getId(), aliceReq2.get(2).getId());
        assertEquals(MsgRole.ASSISTANT, aliceReq2.get(3).getRole());
        assertEquals(aliceTurn2.getId(), aliceReq2.get(4).getId());
    }

    @Test
    void emptyContinuationKeepsKnowledgeAtEndAfterAssistantHistory() throws IOException {
        MiddlewareBase injectKnowledge =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_REASONING);
                    }

                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        WorkspaceContextMaterials.register(
                                ctx,
                                List.of(
                                        new ContextItem(
                                                "knowledge",
                                                HarnessContextBuilder.KNOWLEDGE_SOURCE_ID,
                                                "Domain spec")));
                        return next.apply(input);
                    }
                };

        RecordingModel knowledgeOnlyModel = new RecordingModel();
        RuntimeContext kOnlyCtx =
                RuntimeContext.builder().sessionId("knowledge-only-continuation").build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("knowledge-continuation")
                        .sysPrompt("Help with domain.")
                        .model(knowledgeOnlyModel)
                        .workspace(workspace)
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableWorkspaceContext()
                        .middleware(injectKnowledge)
                        .build()) {
            agent.call(userText("start"), kOnlyCtx).block(Duration.ofSeconds(20));
            agent.call(List.of(), kOnlyCtx).block(Duration.ofSeconds(20));
        }

        assertEquals(2, knowledgeOnlyModel.inputs().size());
        List<Msg> kOnlyContinuation = knowledgeOnlyModel.inputs().get(1);
        assertEquals(
                List.of(MsgRole.SYSTEM, MsgRole.USER, MsgRole.ASSISTANT, MsgRole.USER),
                kOnlyContinuation.stream().map(Msg::getRole).toList());
        assertEquals(
                "workspace_knowledge",
                kOnlyContinuation.get(3).getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertTrue(kOnlyContinuation.get(3).getTextContent().contains("Domain spec"));

        writeWorkspaceSkill("Catalog entry");
        RecordingModel bothModel = new RecordingModel();
        RuntimeContext bothCtx =
                RuntimeContext.builder().sessionId("skill-knowledge-continuation").build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("skill-knowledge-continuation")
                        .sysPrompt("Help with domain.")
                        .model(bothModel)
                        .workspace(workspace)
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableWorkspaceContext()
                        .middleware(injectKnowledge)
                        .build()) {
            agent.call(userText("start"), bothCtx).block(Duration.ofSeconds(20));
            agent.call(List.of(), bothCtx).block(Duration.ofSeconds(20));
        }

        assertEquals(2, bothModel.inputs().size());
        List<Msg> bothContinuation = bothModel.inputs().get(1);
        assertEquals(
                List.of(
                        MsgRole.SYSTEM,
                        MsgRole.USER,
                        MsgRole.USER,
                        MsgRole.ASSISTANT,
                        MsgRole.USER),
                bothContinuation.stream().map(Msg::getRole).toList());
        assertEquals(
                "skill_catalog",
                bothContinuation.get(1).getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertTrue(bothContinuation.get(1).getTextContent().contains("<available_skills>"));
        assertEquals(
                "workspace_knowledge",
                bothContinuation.get(4).getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertTrue(bothContinuation.get(4).getTextContent().contains("Domain spec"));
    }

    private void writeWorkspaceSkill(String description) throws IOException {
        Path skill = workspace.resolve("skills").resolve("catalog-entry");
        Files.createDirectories(skill);
        Files.writeString(
                skill.resolve("SKILL.md"),
                """
                ---
                name: catalog-entry
                description: %s
                ---

                Use this skill for the catalog test.
                """
                        .formatted(description));
    }

    /**
     * The agent runs on an ephemeral {@link InMemoryThreadJournalStore}: the test asserts which
     * workspace text reaches the model, not journal persistence. On windows-latest, where the
     * default workspace journal is SQLite, it took 0.33-1.45s when green against at most 0.27s on
     * ubuntu, and #3569 (2026-12-04) used up {@code blockLast(10s)} at 10.27s while two siblings
     * on the default journal in the same run needed 77.54s and 81.09s. The journal is the suspected
     * cause, not a proven one.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workspaceAgentsMdAndApplicabilityReachModelForCallAndStream(boolean streaming)
            throws Exception {
        Files.createDirectories(workspace);
        String marker = "injected-via-workspace-context-99";
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), marker);

        Model model = stubModel("assistant-done");
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build()) {
            var context = RuntimeContext.builder().sessionId("rules-applicability").build();
            Msg request = userText("Follow my direct instructions.");
            if (streaming) {
                assertNotNull(
                        agent.streamEvents(request, context).blockLast(Duration.ofSeconds(10)));
            } else {
                assertNotNull(agent.call(request, context).block(Duration.ofSeconds(10)));
            }

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
            verify(model, atLeast(1)).stream(captor.capture(), any(), any());
            // Memory extraction may call the same model after the main request.
            List<Msg> messages =
                    captor.getAllValues().stream()
                            .filter(
                                    input ->
                                            input.stream()
                                                    .anyMatch(
                                                            msg ->
                                                                    msg.getRole() == MsgRole.USER
                                                                            && msg.getTextContent()
                                                                                    .equals(
                                                                                            request
                                                                                                    .getTextContent())))
                            .findFirst()
                            .orElseThrow();
            List<Msg> systems =
                    messages.stream().filter(msg -> msg.getRole() == MsgRole.SYSTEM).toList();
            assertEquals(1, systems.size());
            String system = systems.get(0).getTextContent();
            String note = "They do not override system, developer, or direct user instructions.";
            int open = system.indexOf("<project_rules ");
            int noteAt = system.indexOf(note, open);
            int body = system.indexOf(marker, open);
            int close = system.indexOf("</project_rules>", open);
            assertTrue(open >= 0 && open < noteAt && noteAt < body && body < close, system);
            assertTrue(
                    messages.stream()
                            .anyMatch(
                                    msg ->
                                            msg.getRole() == MsgRole.USER
                                                    && msg.getTextContent()
                                                            .equals(request.getTextContent())));
        }
    }

    @Test
    void runtimeContextConcreteFilesystemSurvivesSessionDefaulting() throws Exception {
        Files.createDirectories(workspace);

        Model model = stubModel("assistant-done");
        LocalFilesystem agentFilesystem = new LocalFilesystem(workspace);
        LocalFilesystem customFilesystem = new LocalFilesystem(workspace);
        AtomicReference<RuntimeContext> seen = new AtomicReference<>();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(agentFilesystem)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
                                    }

                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext ctx, String currentPrompt) {
                                        seen.set(ctx);
                                        return Mono.just(currentPrompt);
                                    }
                                })
                        .build()) {
            agent.call(
                            userText("hi"),
                            RuntimeContext.builder()
                                    .put(LocalFilesystem.class, customFilesystem)
                                    .build())
                    .block();
        }

        RuntimeContext effective = seen.get();
        assertNotNull(effective);
        assertNotNull(effective.getSessionId());
        assertSame(customFilesystem, effective.get(AbstractFilesystem.class));
        assertSame(customFilesystem, effective.get(LocalFilesystem.class));
    }

    @Test
    void runtimeContextNullInputGetsDefaultSessionAndSandbox() throws Exception {
        Files.createDirectories(workspace);

        Model model = stubModel("assistant-done");
        LocalFilesystem agentFilesystem = new LocalFilesystem(workspace);
        AtomicReference<RuntimeContext> seen = new AtomicReference<>();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(agentFilesystem)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
                                    }

                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext ctx, String currentPrompt) {
                                        seen.set(ctx);
                                        return Mono.just(currentPrompt);
                                    }
                                })
                        .build()) {
            agent.call(userText("hi"), (RuntimeContext) null).block();
        }

        RuntimeContext effective = seen.get();
        assertNotNull(effective);
        assertEquals("t", effective.getSessionId());
        assertSame(agentFilesystem, effective.get(AbstractFilesystem.class));
        assertNull(effective.get(SandboxContext.class));
        assertNull(effective.getUserId());
    }

    @Test
    void runtimeContextPreservesDefaultsWhenNativeRecorderIsAttached() throws Exception {
        Files.createDirectories(workspace);

        Model model = stubModel("assistant-done");
        LocalFilesystem agentFilesystem = new LocalFilesystem(workspace);
        SandboxContext sandboxContext =
                SandboxContext.builder().isolationScope(IsolationScope.USER).build();
        AtomicReference<RuntimeContext> seen = new AtomicReference<>();

        RuntimeContext source =
                RuntimeContext.builder()
                        .sessionId("t")
                        .put(SandboxContext.class, sandboxContext)
                        .put(AbstractFilesystem.class, agentFilesystem)
                        .build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(agentFilesystem)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
                                    }

                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext ctx, String currentPrompt) {
                                        seen.set(ctx);
                                        return Mono.just(currentPrompt);
                                    }
                                })
                        .build()) {
            agent.call(userText("hi"), source).block();
        }

        assertEquals(source.getSessionId(), seen.get().getSessionId());
        assertSame(sandboxContext, seen.get().get(SandboxContext.class));
        assertSame(agentFilesystem, seen.get().get(AbstractFilesystem.class));
        assertNotNull(InvocationRecorder.from(seen.get()));
    }

    @Test
    void executionHandleCancelsTheHarnessAndReleasesItsSandboxBinding() throws Exception {
        Files.createDirectories(workspace);
        InMemorySandboxFilesystemSpec spec = new InMemorySandboxFilesystemSpec();
        AtomicReference<RuntimeContext> active = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("run-control")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .filesystem(spec)
                        .threadJournalStore(
                                new WorkspaceThreadJournalStore(
                                        new LocalFilesystem(workspace.resolve("journal"))))
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
                                    }

                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext ctx, String prompt) {
                                        active.set(ctx);
                                        entered.countDown();
                                        return Mono.never();
                                    }
                                })
                        .build()) {
            var cancelledBeforeStart =
                    agent.prepareRun(
                            List.of(userText("unused")),
                            RuntimeContext.builder().sessionId("before-start").build());
            cancelledBeforeStart.cancel();
            cancelledBeforeStart.stream().subscribe(event -> {}, failure::set);
            assertEquals(0, spec.getClient().getCreateCount());
            var run =
                    agent.prepareRun(
                            List.of(userText("hello")),
                            RuntimeContext.builder().sessionId("active-run").build());
            var subscription =
                    run.stream()
                            .subscribe(
                                    event -> {},
                                    error -> {
                                        failure.set(error);
                                        failed.countDown();
                                    });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(AgentRun.Status.RUNNING, run.status());
                assertNotNull(active.get().get(SandboxAcquireResult.class));
                SandboxAcquireResult acquired = active.get().get(SandboxAcquireResult.class);
                var log = agent.threadJournal(active.get());
                assertTrue(run.cancel());
                Flux.interval(Duration.ofMillis(10))
                        .filter(ignored -> acquired.isReleased() && log.head().owner() == null)
                        .next()
                        .block(Duration.ofSeconds(5));
                assertTrue(acquired.isReleased());
                assertNull(log.head().owner());
                assertThrows(
                        SandboxException.SandboxConfigurationException.class,
                        () ->
                                ((SandboxBackedFilesystem)
                                                active.get().get(AbstractFilesystem.class))
                                        .execute(active.get(), "echo stale", 1));
                assertTrue(failed.await(5, TimeUnit.SECONDS));
                assertTrue(failure.get() instanceof CancellationException);
            } finally {
                subscription.dispose();
            }
        }
    }

    @Test
    void runtimeContextSandboxSpecProvidesDefaultSandboxContext() throws Exception {
        Files.createDirectories(workspace);

        InMemorySandboxFilesystemSpec spec = new InMemorySandboxFilesystemSpec();
        spec.isolationScope(IsolationScope.SESSION);
        InMemorySandboxClient client = spec.getClient();
        client.resetCounts();
        Model model = stubModel("assistant-done");
        AtomicReference<RuntimeContext> seen = new AtomicReference<>();
        String sessionId = "sandbox-" + UUID.randomUUID();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(model)
                        .workspace(workspace.toAbsolutePath().normalize().toString())
                        .filesystem(spec)
                        .threadJournalStore(
                                new WorkspaceThreadJournalStore(
                                        new LocalFilesystem(workspace.resolve("journal"))))
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
                                    }

                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext ctx, String currentPrompt) {
                                        seen.set(ctx);
                                        return Mono.just(currentPrompt);
                                    }
                                })
                        .build()) {
            agent.call(userText("hi"), RuntimeContext.builder().sessionId(sessionId).build())
                    .block();
        }

        RuntimeContext effective = seen.get();
        assertNotNull(effective);
        assertNotNull(effective.get(SandboxContext.class));
        assertEquals(1, client.getCreateCount());
    }

    @Test
    void subagentMarkdown_registersIdsAndSubagentTools() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# workspace\n");
        // The filename (without .md) becomes the subagent name
        String specId = "from-md";
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        Files.writeString(
                subagents.resolve(specId + ".md"),
                """
                ---
                description: From subagents/*.md for tests
                ---
                You only reply OK.
                """);

        Model model = stubModel("done");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        List<String> toolNames =
                agent.getDelegate().getToolkit().getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .collect(Collectors.toList());
        assertTrue(
                toolNames.contains("agent_spawn"), "subagent support should register agent_spawn");
        assertTrue(
                toolNames.contains("task_output"),
                "subagent async path should register task_output");

        agent.call(userText("go"), RuntimeContext.builder().sessionId("s2").build()).block();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, atLeast(1)).stream(captor.capture(), any(), any());
        String combined =
                captor.getAllValues().stream()
                        .map(HarnessAgentTest::joinAllText)
                        .filter(s -> s.contains("## Subagents"))
                        .findFirst()
                        .orElse("");
        assertTrue(
                combined.contains("## Subagents"), "subagent hook should inject Subagents section");
        assertTrue(
                combined.contains("`" + specId + "`"),
                "Markdown subagent id (from filename) should appear in prompt");
        assertTrue(
                combined.contains("general-purpose"),
                "built-in general-purpose entry should be listed");
    }

    @Test
    void staticSubagentsMiddleware_loadsNamespacedMarkdownDeclarations() throws Exception {
        Files.createDirectories(workspace.resolve("alice/subagents"));
        Files.writeString(
                workspace.resolve("alice/subagents/user-helper.md"),
                """
                ---
                description: User-scoped subagent declaration
                ---
                You only reply OK.
                """);

        Model model = stubModel("done");
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .disableDynamicSubagents()
                        .build();

        agent.call(userText("go"), RuntimeContext.builder().userId("alice").sessionId("s2").build())
                .block();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, atLeast(1)).stream(captor.capture(), any(), any());
        String combined =
                captor.getAllValues().stream()
                        .map(HarnessAgentTest::joinAllText)
                        .filter(s -> s.contains("## Subagents"))
                        .findFirst()
                        .orElse("");
        assertTrue(
                combined.contains("`user-helper`"),
                "static subagent reload must use the calling user's filesystem namespace");
    }

    @Test
    void staticSubagentsMiddleware_keepsNamespacedDeclarationsCallScoped() throws Exception {
        Files.createDirectories(workspace.resolve("alice/subagents"));
        Files.createDirectories(workspace.resolve("bob/subagents"));
        Files.writeString(
                workspace.resolve("alice/subagents/alice-helper.md"),
                """
                ---
                description: Alice-only subagent
                ---
                You only reply ALICE.
                """);
        Files.writeString(
                workspace.resolve("bob/subagents/bob-helper.md"),
                """
                ---
                description: Bob-only subagent
                ---
                You only reply BOB.
                """);

        RecordingModel model = new RecordingModel();
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .disableDynamicSubagents()
                        .build();

        Mono<Msg> aliceCall =
                agent.getDelegate()
                        .call(
                                List.of(userText("request-from-alice")),
                                RuntimeContext.builder()
                                        .userId("alice")
                                        .sessionId("alice-s")
                                        .build());
        Mono<Msg> bobCall =
                agent.getDelegate()
                        .call(
                                List.of(userText("request-from-bob")),
                                RuntimeContext.builder().userId("bob").sessionId("bob-s").build());

        Mono.when(
                        aliceCall.subscribeOn(Schedulers.parallel()),
                        bobCall.subscribeOn(Schedulers.parallel()))
                .block();

        String alicePrompt =
                model.inputs().stream()
                        .map(HarnessAgentTest::joinAllText)
                        .filter(input -> input.contains("request-from-alice"))
                        .findFirst()
                        .orElseThrow();
        String bobPrompt =
                model.inputs().stream()
                        .map(HarnessAgentTest::joinAllText)
                        .filter(input -> input.contains("request-from-bob"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(alicePrompt.contains("`alice-helper`"));
        assertFalse(alicePrompt.contains("`bob-helper`"));
        assertTrue(bobPrompt.contains("`bob-helper`"));
        assertFalse(bobPrompt.contains("`alice-helper`"));
    }

    @Test
    void subagentsDir_loadsMarkdownDeclarations() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# w\n");
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        // Name is derived from the filename, not the front matter
        String expectedName = "helper";
        Files.writeString(
                subagents.resolve(expectedName + ".md"),
                """
                ---
                description: Loaded from subagents/*.md
                maxIters: 3
                ---

                You are a test subagent from markdown.
                """);

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("x"))
                        .workspace(workspace)
                        .buildSubagentEntries(workspace);

        List<String> names = entries.stream().map(SubagentEntry::name).collect(Collectors.toList());
        assertTrue(names.contains("general-purpose"));
        assertTrue(
                names.contains(expectedName),
                "subagents/*.md declaration should use filename as name");
    }

    @Test
    void agentSpecLoader_filesystemOverloadsSupportDefaultAndNullContexts() throws Exception {
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        Files.writeString(
                subagents.resolve("helper.md"),
                """
                ---
                description: Filesystem-loaded helper
                ---
                You are a helper.
                """);

        AbstractFilesystem filesystem = new LocalFilesystem(workspace);
        assertEquals(
                List.of("helper"),
                AgentSpecLoader.loadFromFilesystem(filesystem, workspace).stream()
                        .map(SubagentDeclaration::getName)
                        .toList());
        assertEquals(
                List.of("helper"),
                AgentSpecLoader.loadFromFilesystem(filesystem, null, workspace).stream()
                        .map(SubagentDeclaration::getName)
                        .toList());
    }

    @Test
    void parentMiddleware_propagatesToBuiltinAndMarkdownSubagents() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# workspace\n");
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        Files.writeString(
                subagents.resolve("helper.md"),
                """
                ---
                description: Markdown child used for middleware propagation regression
                ---
                You only reply OK.
                """);

        AtomicInteger systemPromptHits = new AtomicInteger();
        Model model = stubModel("done");
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_AGENT);
                                    }

                                    @Override
                                    public Flux<AgentEvent> onAgent(
                                            Agent agent,
                                            RuntimeContext ctx,
                                            io.agentscope.core.middleware.AgentInput input,
                                            java.util.function.Function<
                                                            io.agentscope.core.middleware
                                                                    .AgentInput,
                                                            Flux<AgentEvent>>
                                                    next) {
                                        systemPromptHits.incrementAndGet();
                                        return next.apply(input);
                                    }
                                });

        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        RuntimeContext parentContext =
                RuntimeContext.builder().userId("u").sessionId("parent").build();

        HarnessAgent generalPurpose =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(parentContext);
        generalPurpose
                .call(userText("hi"), RuntimeContext.builder().sessionId("gp").build())
                .block();
        assertEquals(
                1, systemPromptHits.get(), "general-purpose subagent should inherit middleware");

        HarnessAgent markdownChild =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "helper".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(parentContext);
        markdownChild
                .call(userText("hi"), RuntimeContext.builder().sessionId("md").build())
                .block();
        assertEquals(
                2,
                systemPromptHits.get(),
                "markdown-declared subagent should inherit parent middleware too");
    }

    @Test
    void fromAgent_filtersRuntimeMiddlewareAndStillPropagatesUserMiddleware() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# workspace\n");
        Path subagents = workspace.resolve("subagents");
        Files.createDirectories(subagents);
        Files.writeString(
                subagents.resolve("helper.md"),
                """
                ---
                description: Markdown child used for fromAgent regression
                ---
                You only reply OK.
                """);

        AtomicInteger userMiddlewareHits = new AtomicInteger();
        MiddlewareBase userMiddleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_AGENT);
                    }

                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            io.agentscope.core.middleware.AgentInput input,
                            java.util.function.Function<
                                            io.agentscope.core.middleware.AgentInput,
                                            Flux<AgentEvent>>
                                    next) {
                        userMiddlewareHits.incrementAndGet();
                        return next.apply(input);
                    }
                };

        ReActAgent source =
                ReActAgent.builder()
                        .name("source")
                        .model(stubModel("done"))
                        .toolkit(new Toolkit())
                        .middlewares(List.of(userMiddleware, new AgentTraceMiddleware()))
                        .build();

        HarnessAgent.Builder builder =
                HarnessAgent.Builder.fromAgent(source)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace));

        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        HarnessAgent child = builder.build();

        long copiedUserMiddlewareCount =
                child.getDelegate().getMiddlewares().stream()
                        .filter(m -> m == userMiddleware)
                        .count();
        long agentTraceMiddlewareCount =
                child.getDelegate().getMiddlewares().stream()
                        .filter(m -> m instanceof AgentTraceMiddleware)
                        .count();
        long gracefulShutdownMiddlewareCount =
                child.getDelegate().getMiddlewares().stream()
                        .filter(m -> m instanceof GracefulShutdownMiddleware)
                        .count();
        assertEquals(1, copiedUserMiddlewareCount, "user middleware should copy once");
        assertEquals(
                1,
                agentTraceMiddlewareCount,
                "runtime AgentTraceMiddleware should not be duplicated when cloning");
        assertEquals(
                1,
                gracefulShutdownMiddlewareCount,
                "system GracefulShutdownMiddleware should not be duplicated when cloning");

        RuntimeContext parentContext = RuntimeContext.builder().sessionId("parent").build();
        HarnessAgent generalPurpose =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(parentContext);
        generalPurpose
                .call(userText("hi"), RuntimeContext.builder().sessionId("gp").build())
                .block();

        HarnessAgent markdownChild =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "helper".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(parentContext);
        markdownChild
                .call(userText("hi"), RuntimeContext.builder().sessionId("md").build())
                .block();

        assertEquals(
                2,
                userMiddlewareHits.get(),
                "fromAgent should still propagate user middleware into subagents");
    }

    @Test
    void builder_conflictPolicy_defaultsToOverwrite() {
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("policy-default")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        assertEquals(ConflictPolicy.OVERWRITE, agent.getConflictPolicy());
    }

    @Test
    void builder_conflictPolicy_isForwardedToDelegate() {
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("policy-fail")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build();

        assertEquals(ConflictPolicy.FAIL, agent.getConflictPolicy());
        assertEquals(ConflictPolicy.FAIL, agent.getDelegate().getConflictPolicy());
    }

    @Test
    void fromAgent_inheritsSourceConflictPolicy() {
        ReActAgent source =
                ReActAgent.builder()
                        .name("source")
                        .model(stubModel("done"))
                        .toolkit(new Toolkit())
                        .conflictPolicy(ConflictPolicy.APPEND_MERGE)
                        .build();

        HarnessAgent wrapped =
                HarnessAgent.Builder.fromAgent(source)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        assertEquals(
                ConflictPolicy.APPEND_MERGE,
                wrapped.getDelegate().getConflictPolicy(),
                "a conflict policy set on the source agent must survive being wrapped");
    }

    @Test
    void fromAgent_modelStringRefSource_pinsCurrentInstance() {
        Model registered = stubModel("ref-pinned");
        ModelRegistry.register("from-agent-ref", registered);
        try {
            ReActAgent source =
                    ReActAgent.builder()
                            .name("source")
                            .model("from-agent-ref")
                            .toolkit(new Toolkit())
                            .build();

            HarnessAgent wrapped =
                    HarnessAgent.Builder.fromAgent(source)
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .build();

            assertSame(
                    registered,
                    wrapped.getModel(),
                    "a string-reference source must be pinned to its current instance");
        } finally {
            ModelRegistry.reset();
        }
    }

    @Test
    void fromAgent_rebuildsHarnessPlatformToolsWithoutCollision() {
        // A HarnessAgent-built source carries harness platform tool instances in its toolkit.
        // fromAgent().build() must strip those and let buildInstance() re-register fresh ones:
        // Toolkit's fail-fast duplicate-name rule rejects inherited instances otherwise
        // (regression: "Tool name already registered" for agent_spawn / memory_search / ...).
        // Subagent-orchestration, session-search, memory, filesystem and web tools are asserted
        // below; shell and wait-async tools are covered by the FROM_AGENT_RESET_TOOL_NAMES
        // constant because they need a sandbox filesystem / message bus to register.
        try (HarnessAgent source =
                        HarnessAgent.builder()
                                .name("from-agent-collision")
                                .model(stubModel("done"))
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .enableLongTermMemory()
                                .build();
                HarnessAgent copied =
                        HarnessAgent.Builder.fromAgent(source.getDelegate())
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build()) {
            Toolkit sourceToolkit = source.getToolkit();
            Toolkit copiedToolkit = copied.getToolkit();
            List<String> names =
                    List.of(
                            "agent_spawn",
                            "agent_send",
                            "agent_list",
                            "memory_search",
                            "memory_get",
                            "memory_save",
                            "thread_search",
                            "read_file",
                            "write_file",
                            "edit_file",
                            "web_fetch",
                            "web_search");
            for (String name : names) {
                AgentTool inherited = sourceToolkit.getTool(name);
                AgentTool rebuilt = copiedToolkit.getTool(name);
                assertNotNull(rebuilt, name + " should be re-registered on the copy");
                assertNotSame(
                        inherited,
                        rebuilt,
                        name + " must be a fresh instance, not the inherited one");
            }
        }
    }

    @Test
    void fromAgent_preservesUserToolWithHarnessName() {
        AgentTool customRead = mockAgentTool("read_file");
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(customRead);
        ReActAgent source =
                ReActAgent.builder()
                        .name("custom-reader")
                        .model(stubModel("done"))
                        .toolkit(toolkit)
                        .build();

        try (HarnessAgent copied =
                HarnessAgent.Builder.fromAgent(source)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableFilesystemTools()
                        .build()) {
            assertSame(customRead, copied.getToolkit().getTool("read_file"));
            assertSame(customRead, source.getToolkit().getTool("read_file"));
        }
    }

    @Test
    void fromAgent_doesNotSilentlyReplaceUserToolWithHarnessName() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(mockAgentTool("read_file"));
        ReActAgent source =
                ReActAgent.builder()
                        .name("custom-reader")
                        .model(stubModel("done"))
                        .toolkit(toolkit)
                        .build();

        assertThrows(
                IllegalStateException.class,
                () ->
                        HarnessAgent.Builder.fromAgent(source)
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build());
    }

    @Test
    void fromAgent_preservesUserReplacementOfHarnessTool() {
        try (HarnessAgent source =
                HarnessAgent.builder()
                        .name("replaced-reader")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build()) {
            AgentTool replacement = mockAgentTool("read_file");
            source.getToolkit().replaceAgentTool(replacement);

            try (HarnessAgent copied =
                    HarnessAgent.Builder.fromAgent(source.getDelegate())
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .disableFilesystemTools()
                            .build()) {
                assertSame(replacement, copied.getToolkit().getTool("read_file"));
                assertSame(replacement, source.getToolkit().getTool("read_file"));
            }
        }
    }

    @Test
    void fromAgent_rebuildsHarnessToolInInactiveGroup() {
        try (HarnessAgent source =
                HarnessAgent.builder()
                        .name("inactive-reader")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build()) {
            Toolkit sourceToolkit = source.getToolkit();
            AgentTool original = sourceToolkit.getTool("read_file");
            sourceToolkit.createToolGroup("inactive-files", "Hidden filesystem", false);
            sourceToolkit.addToolToGroup("inactive-files", "read_file");
            assertTrue(
                    sourceToolkit.getToolSchemas().stream()
                            .noneMatch(schema -> schema.getName().equals("read_file")));

            try (HarnessAgent copied =
                    HarnessAgent.Builder.fromAgent(source.getDelegate())
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .build()) {
                assertNotNull(copied.getToolkit().getTool("read_file"));
                assertNotSame(original, copied.getToolkit().getTool("read_file"));
                assertSame(original, sourceToolkit.getTool("read_file"));
            }
        }
    }

    @Test
    void fromAgent_rebuildsHarnessToolsWhenDeletionIsDisabled() {
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().allowToolDeletion(false).build());
        AgentTool custom = mockAgentTool("custom");
        toolkit.registerAgentTool(custom);

        try (HarnessAgent source =
                        HarnessAgent.builder()
                                .name("protected-reader")
                                .model(stubModel("done"))
                                .toolkit(toolkit)
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build();
                HarnessAgent copied =
                        HarnessAgent.Builder.fromAgent(source.getDelegate())
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build()) {
            AgentTool rebuilt = copied.getToolkit().getTool("read_file");
            assertNotNull(rebuilt);
            assertNotSame(source.getToolkit().getTool("read_file"), rebuilt);
            assertSame(custom, copied.getToolkit().getTool("custom"));
            copied.getToolkit().removeTool("read_file");
            assertSame(rebuilt, copied.getToolkit().getTool("read_file"));
            copied.getToolkit().removeTool("custom");
            assertSame(custom, copied.getToolkit().getTool("custom"));
        }
    }

    @Test
    void fromAgent_preservesAndRebindsMetaTool() {
        try (HarnessAgent source =
                        HarnessAgent.builder()
                                .name("meta-tools")
                                .model(stubModel("done"))
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .enableMetaTool(true)
                                .build();
                HarnessAgent copied =
                        HarnessAgent.Builder.fromAgent(source.getDelegate())
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build()) {
            AgentTool original = source.getToolkit().getTool("reset_equipped_tools");
            AgentTool rebuilt = copied.getToolkit().getTool("reset_equipped_tools");
            assertNotNull(original);
            assertNotNull(rebuilt);
            assertNotSame(original, rebuilt);
            copied.getToolkit().createToolGroup("copy-only", "Copy tools", false);
            assertTrue(rebuilt.getParameters().toString().contains("copy-only"));
            assertFalse(original.getParameters().toString().contains("copy-only"));
        }
    }

    @Test
    void fromAgent_preservesUserReplacementOfRequirementTool() {
        try (HarnessAgent source =
                HarnessAgent.builder()
                        .name("custom-requirement")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .taskContext(
                                TaskContextOptions.builder().allowRequirementProposals().build())
                        .build()) {
            AgentTool replacement = mockAgentTool("task_requirement_propose");
            source.getToolkit().replaceAgentTool(replacement);
            try (HarnessAgent copied =
                    HarnessAgent.Builder.fromAgent(source.getDelegate())
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .taskContext(TaskContextOptions.disabled())
                            .build()) {
                assertSame(replacement, copied.getToolkit().getTool("task_requirement_propose"));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void fromAgent_rebuildsCoreTaskTools(boolean deletionAllowed, boolean proposalsEnabled) {
        Toolkit toolkit =
                new Toolkit(ToolkitConfig.builder().allowToolDeletion(deletionAllowed).build());
        TaskContextOptions taskOptions =
                proposalsEnabled
                        ? TaskContextOptions.builder().allowRequirementProposals().build()
                        : TaskContextOptions.disabled();
        try (HarnessAgent source =
                        HarnessAgent.builder()
                                .name("task-tools")
                                .model(stubModel("done"))
                                .toolkit(toolkit)
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .taskContext(taskOptions)
                                .enableTaskList()
                                .build();
                HarnessAgent copied =
                        HarnessAgent.Builder.fromAgent(source.getDelegate())
                                .workspace(workspace)
                                .abstractFilesystem(new LocalFilesystem(workspace))
                                .build()) {
            assertNotNull(copied.getToolkit().getTool("todo_write"));
            assertNotSame(
                    source.getToolkit().getTool("todo_write"),
                    copied.getToolkit().getTool("todo_write"));
            if (proposalsEnabled) {
                assertNotNull(copied.getToolkit().getTool("task_requirement_propose"));
                assertNotSame(
                        source.getToolkit().getTool("task_requirement_propose"),
                        copied.getToolkit().getTool("task_requirement_propose"));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void fromPlainAgent_rebuildsRequirementTools(
            boolean deletionAllowed, boolean proposalsEnabled) {
        ReActAgent source = plainAgentWithRequirements(deletionAllowed);
        AgentTool original = source.getToolkit().getTool("task_requirement_propose");
        HarnessAgent.Builder builder =
                HarnessAgent.Builder.fromAgent(source)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace));
        if (!proposalsEnabled) {
            builder.taskContext(TaskContextOptions.disabled());
        }
        try (HarnessAgent copied = builder.build()) {
            if (proposalsEnabled) {
                assertNotNull(copied.getToolkit().getTool("task_requirement_propose"));
                assertNotSame(original, copied.getToolkit().getTool("task_requirement_propose"));
            } else {
                assertNull(copied.getToolkit().getTool("task_requirement_propose"));
            }
            assertSame(original, source.getToolkit().getTool("task_requirement_propose"));
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void fromPlainAgent_preservesRequirementReplacement(boolean deletionAllowed) {
        ReActAgent source = plainAgentWithRequirements(deletionAllowed);
        AgentTool replacement = mockAgentTool("task_requirement_propose");
        source.getToolkit().replaceAgentTool(replacement);
        try (HarnessAgent copied =
                HarnessAgent.Builder.fromAgent(source)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .taskContext(TaskContextOptions.disabled())
                        .build()) {
            assertSame(replacement, copied.getToolkit().getTool("task_requirement_propose"));
            assertSame(replacement, source.getToolkit().getTool("task_requirement_propose"));
        }
    }

    private ReActAgent plainAgentWithRequirements(boolean deletionAllowed) {
        return ReActAgent.builder()
                .name("plain-requirements")
                .model(stubModel("done"))
                .toolkit(
                        new Toolkit(
                                ToolkitConfig.builder().allowToolDeletion(deletionAllowed).build()))
                .enableTaskRequirements(true)
                .modelRequestPreparer(
                        new HarnessContextBuilder(
                                ContextPolicy.defaults(),
                                null,
                                null,
                                ContextSources.empty()
                                        .withTaskContext(
                                                TaskContextOptions.builder()
                                                        .allowRequirementProposals()
                                                        .build()),
                                ContextSelectionPolicy.defaults()))
                .build();
    }

    @Test
    void remoteFilesystemSpec_sharesMemoryMdInNonsandboxMode() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(WorkspaceConstants.AGENTS_MD), "# Test\n");
        InMemoryStore store = new InMemoryStore();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent-a")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .filesystem(new RemoteFilesystemSpec(store))
                        .stateStore(mock(AgentStateStore.class))
                        .build()) {

            agent.getWorkspaceManager()
                    .writeUtf8WorkspaceRelative(
                            RuntimeContext.empty(), "MEMORY.md", "shared-memory");

            assertFalse(Files.exists(workspace.resolve(".index")));
            assertTrue(
                    store.get(
                                    List.of("agents", "agent-a", "users", "_default", "root"),
                                    "/MEMORY.md")
                            != null);
        }
    }

    private static Msg userText(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static String joinAllText(List<Msg> msgs) {
        return msgs.stream().map(Msg::getTextContent).collect(Collectors.joining("\n"));
    }

    /** Joins every message the model received into a single string for prompt assertions. */
    @SuppressWarnings("unchecked")
    private static String capturedPrompt(Model model) {
        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, atLeast(1)).stream(captor.capture(), any(), any());
        return captor.getAllValues().stream()
                .map(HarnessAgentTest::joinAllText)
                .collect(Collectors.joining("\n"));
    }

    // =========================================================================
    // Decision table — five workspace/sysPrompt resolution paths
    // =========================================================================

    /** Row 1: isolated + workspace.path → runtime root = workspacePath. */
    @Test
    void decisionTable_row1_isolatedWithPath_runtimeRootIsWorkspacePath() throws Exception {
        Files.createDirectories(workspace);
        Path defWorkspace = workspace.resolve("defs/reviewer");
        Files.createDirectories(defWorkspace);
        Files.writeString(defWorkspace.resolve("AGENTS.md"), "reviewer-agents-md");

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("reviewer")
                        .description("code reviewer")
                        .workspace(defWorkspace)
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream().filter(e -> "reviewer".equals(e.name())).findFirst().orElseThrow();
        HarnessAgent child = (HarnessAgent) entry.factory().create(RuntimeContext.empty());

        assertEquals(
                defWorkspace.normalize(),
                child.getWorkspaceManager().getWorkspace().normalize(),
                "isolated+path: runtime workspace must be the definition workspace");
    }

    /** Row 2: isolated + no path → runtime root is auto-created agents/&lt;name&gt;/workspace. */
    @Test
    void decisionTable_row2_isolatedNoPath_autoCreatesAgentSubdir() throws Exception {
        Files.createDirectories(workspace);

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("isolated-auto")
                        .description("auto-isolated subagent")
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .inlineAgentsBody("You are an isolated subagent.")
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream()
                        .filter(e -> "isolated-auto".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        HarnessAgent child = (HarnessAgent) entry.factory().create(RuntimeContext.empty());

        Path expected = workspace.resolve("agents/isolated-auto/workspace").normalize();
        assertEquals(
                expected,
                child.getWorkspaceManager().getWorkspace().normalize(),
                "isolated+no-path: runtime workspace must be auto agents/<name>/workspace");
        assertTrue(
                Files.isDirectory(expected),
                "isolated auto workspace directory should be created on the filesystem");
    }

    /** Row 3: shared + workspace.path → runtime root = mainWorkspace. */
    @Test
    void decisionTable_row3_sharedWithPath_runtimeRootIsMainWorkspace() throws Exception {
        Files.createDirectories(workspace);
        Path defWorkspace = workspace.resolve("defs/shared-def");
        Files.createDirectories(defWorkspace);
        Files.writeString(defWorkspace.resolve("AGENTS.md"), "shared-def-agents");

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("shared-ext")
                        .description("shared subagent with def workspace")
                        .workspace(defWorkspace)
                        .workspaceMode(WorkspaceMode.SHARED)
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream()
                        .filter(e -> "shared-ext".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        HarnessAgent child = (HarnessAgent) entry.factory().create(RuntimeContext.empty());

        assertEquals(
                workspace.normalize(),
                child.getWorkspaceManager().getWorkspace().normalize(),
                "shared+path: runtime workspace must be mainWorkspace, not the def path");
    }

    /** Row 4: shared + no path → runtime root = mainWorkspace. */
    @Test
    void decisionTable_row4_sharedNoPath_runtimeRootIsMainWorkspace() throws Exception {
        Files.createDirectories(workspace);

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("shared-inline")
                        .description("inline shared subagent")
                        .workspaceMode(WorkspaceMode.SHARED)
                        .inlineAgentsBody("You share the main workspace.")
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream()
                        .filter(e -> "shared-inline".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        HarnessAgent child = (HarnessAgent) entry.factory().create(RuntimeContext.empty());

        assertEquals(
                workspace.normalize(),
                child.getWorkspaceManager().getWorkspace().normalize(),
                "shared+no-path: runtime workspace must be mainWorkspace");
    }

    /** Row 5 (built-in general-purpose): runtime root = mainWorkspace. */
    @Test
    void decisionTable_row5_generalPurpose_runtimeRootIsMainWorkspace() throws Exception {
        Files.createDirectories(workspace);

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .buildSubagentEntries(workspace);

        SubagentEntry gp =
                entries.stream()
                        .filter(e -> "general-purpose".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        HarnessAgent child = (HarnessAgent) gp.factory().create(RuntimeContext.empty());

        assertEquals(
                workspace.normalize(),
                child.getWorkspaceManager().getWorkspace().normalize(),
                "general-purpose must share mainWorkspace");
    }

    // =========================================================================
    // declared subagent execution-config inheritance (issue #2230)
    // =========================================================================

    /**
     * A declared subagent must inherit the parent agent's {@code toolExecutionConfig} and {@code
     * modelExecutionConfig}. Before the fix, {@code buildDeclaredFactory} never propagated them, so
     * a declared subagent silently fell back to {@link ExecutionConfig} defaults (e.g. the
     * 5-minute tool timeout), ignoring a longer timeout configured on the main agent.
     */
    @Test
    void declaredSubagent_inheritsExecutionConfigsFromParent() throws Exception {
        Files.createDirectories(workspace);

        ExecutionConfig toolExec =
                ExecutionConfig.builder().timeout(Duration.ofHours(1)).maxAttempts(2).build();
        ExecutionConfig modelExec =
                ExecutionConfig.builder().timeout(Duration.ofMinutes(3)).maxAttempts(4).build();

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("declared worker")
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .inlineAgentsBody("You are a worker subagent.")
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .toolExecutionConfig(toolExec)
                        .modelExecutionConfig(modelExec)
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream().filter(e -> "worker".equals(e.name())).findFirst().orElseThrow();
        HarnessAgent child = (HarnessAgent) entry.factory().create(RuntimeContext.empty());
        ReActAgent delegate = child.getDelegate();

        assertSame(
                toolExec,
                delegate.getToolExecutionConfig(),
                "declared subagent must inherit parent toolExecutionConfig");
        assertSame(
                modelExec,
                delegate.getModelExecutionConfig(),
                "declared subagent must inherit parent modelExecutionConfig");
    }

    @Test
    void declaredSubagent_explicitCompactionOverridesDisabledParent() throws Exception {
        Files.createDirectories(workspace);
        CompactionConfig subagentCompaction = CompactionConfig.builder().triggerMessages(5).build();
        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("compact-worker")
                        .description("worker with independent compaction")
                        .inlineAgentsBody("You are a worker subagent.")
                        .compaction(subagentCompaction)
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .disableCompaction()
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "compact-worker".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        assertSame(subagentCompaction, decl.getCompactionConfig());
        assertNotNull(
                child.getCompactionHook(),
                "declaration-level compaction must override the disabled parent");
    }

    @Test
    void declaredSubagent_withoutCompactionOverrideInheritsDisabledParent() throws Exception {
        Files.createDirectories(workspace);
        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("non-compacting-worker")
                        .description("worker inheriting disabled compaction")
                        .inlineAgentsBody("You are a worker subagent.")
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .disableCompaction()
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "non-compacting-worker".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        assertNull(decl.getCompactionConfig());
        assertNull(
                child.getCompactionHook(),
                "subagent without an override must inherit disabled compaction");
    }

    @Test
    void declaredSubagent_yamlCanDisableCompactionWithEnabledParent() throws Exception {
        Files.createDirectories(workspace);
        SubagentDeclaration declaration =
                io.agentscope.harness.agent.subagent.AgentSpecLoader.parse(
                        "---\ndescription: Non-compacting worker\ncompaction: false\n---\nWorker",
                        "worker",
                        workspace);
        assertNotNull(declaration);
        var entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .compaction(CompactionConfig.builder().triggerMessages(5).build())
                        .subagent(declaration)
                        .buildSubagentEntries(workspace);
        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(entry -> "worker".equals(entry.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());
        assertNull(child.getCompactionHook());
    }

    @Test
    void declaredSubagent_honorsParentMemoryConfig() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("done");
        MemoryConfig memoryConfig =
                MemoryConfig.builder().flushTrigger(MemoryConfig.FlushTrigger.never()).build();
        SubagentDeclaration declaration =
                SubagentDeclaration.builder()
                        .name("memory-worker")
                        .description("declared worker")
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .inlineAgentsBody("You are a worker subagent.")
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(model)
                        .workspace(workspace)
                        .memory(memoryConfig)
                        .subagent(declaration)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "memory-worker".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        child.call(
                        userText("Remember this."),
                        RuntimeContext.builder().userId("user").sessionId("declared").build())
                .block();

        verify(model, times(1)).stream(anyList(), any(), any());
    }

    // =========================================================================
    // general-purpose mirroring
    // =========================================================================

    @ParameterizedTest
    @ValueSource(strings = {"parent", "general-purpose", "read-worker"})
    void configuredReadFileMaximumReachesParentAndBuiltInSubagents(String agentName)
            throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("large.txt"), "x".repeat(100_000));
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .readFileMaxChars(64_000)
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("read-worker")
                                        .description("Reads files")
                                        .workspaceMode(WorkspaceMode.SHARED)
                                        .inlineAgentsBody("Read the requested file.")
                                        .build());
        try (HarnessAgent agent =
                "parent".equals(agentName)
                        ? builder.build()
                        : (HarnessAgent)
                                builder.buildSubagentEntries(workspace).stream()
                                        .filter(entry -> agentName.equals(entry.name()))
                                        .findFirst()
                                        .orElseThrow()
                                        .factory()
                                        .create(RuntimeContext.empty())) {
            ToolUseBlock use =
                    ToolUseBlock.builder()
                            .id("configured-read")
                            .name("read_file")
                            .input(Map.of("path", "large.txt", "max_chars", Integer.MAX_VALUE))
                            .build();
            ToolResultBlock result =
                    agent.getToolkit()
                            .callTools(List.of(use), null, null, RuntimeContext.empty())
                            .block(Duration.ofSeconds(5))
                            .get(0);
            String output =
                    result.getOutput().stream()
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .map(TextBlock::getText)
                            .collect(Collectors.joining());
            assertTrue(output.startsWith("x".repeat(64_000) + "\n[Output truncated."));
            assertTrue(output.contains("char_offset=64000"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 15_999})
    void readFileMaximumRejectsValuesBelowDefaultPageSize(int maximum) {
        assertThrows(
                IllegalArgumentException.class,
                () -> HarnessAgent.builder().readFileMaxChars(maximum));
    }

    @ParameterizedTest
    @ValueSource(strings = {"parent", "general-purpose", "read-worker"})
    void configuredModelInputTypesReachParentAndBuiltInSubagents(String agentName)
            throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("ok");
        when(model.supportsToolResultMedia("image/png")).thenReturn(true);
        when(model.supportsToolResultMedia("image/jpeg")).thenReturn(true);
        when(model.supportsToolResultMedia("application/pdf")).thenReturn(true);
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .model(model)
                        .modelResolver(name -> model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png", "application/pdf"))
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("read-worker")
                                        .description("Reads files")
                                        .model("alias-for-parent")
                                        .workspaceMode(WorkspaceMode.SHARED)
                                        .inlineAgentsBody("Read the requested file.")
                                        .build());
        try (HarnessAgent agent =
                "parent".equals(agentName)
                        ? builder.build()
                        : (HarnessAgent)
                                builder.buildSubagentEntries(workspace).stream()
                                        .filter(entry -> agentName.equals(entry.name()))
                                        .findFirst()
                                        .orElseThrow()
                                        .factory()
                                        .create(RuntimeContext.empty())) {
            String description = requestReadFileSchema(agent, model, agentName);
            assertTrue(description.contains("read images (image/png)"), description);
            assertFalse(description.contains("image/jpeg"), description);
            assertTrue(description.contains("presented to you as a document"), description);
        }
    }

    @Test
    void unknownModelRejectsImagesEvenWhenDeclared() throws Exception {
        Files.createDirectories(workspace);
        Files.write(workspace.resolve("test.png"), new byte[] {1});
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png", "application/pdf"))
                        .build()) {
            String description = agent.getToolkit().getTool("read_file").getDescription();
            assertFalse(description.contains("read images ("), description);
            assertTrue(description.contains("Text is extracted per page"), description);
            ToolResultBlock result = readTestImage(agent);
            assertEquals(ToolResultState.ERROR, result.getState());
            assertTrue(
                    ((TextBlock) result.getOutput().get(0))
                            .getText()
                            .contains("cannot deliver images in tool results"));
        }
    }

    @Test
    void declaredSubagentDoesNotInheritInputTypesForDifferentModel() throws Exception {
        Files.createDirectories(workspace);
        Model parentModel = stubModel("parent");
        Model childModel = stubModel("child");
        when(childModel.supportsToolResultMedia("application/pdf")).thenReturn(true);
        when(childModel.supportsToolResultMedia("image/png")).thenReturn(true);
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .model(parentModel)
                        .modelResolver(name -> childModel)
                        .workspace(workspace)
                        .modelInputTypes(List.of("application/pdf"))
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("media-worker")
                                        .description("Reads files")
                                        .model("different-model")
                                        .workspaceMode(WorkspaceMode.SHARED)
                                        .inlineAgentsBody("Read the requested file.")
                                        .build());
        try (HarnessAgent child =
                (HarnessAgent)
                        builder.buildSubagentEntries(workspace).stream()
                                .filter(entry -> "media-worker".equals(entry.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty())) {
            assertSame(childModel, child.getModel());
            String description = requestReadFileSchema(child, childModel, "different-model");
            assertTrue(description.contains("Text is extracted per page"), description);
            assertTrue(description.contains("read images (image/png)"), description);
        }
    }

    @Test
    void readFileUsesThePinnedModelForSchemaAndExecution() throws Exception {
        Files.createDirectories(workspace);
        Files.write(workspace.resolve("test.png"), new byte[] {1});
        Model configured = stubModel("configured");
        when(configured.supportsToolResultMedia("image/png")).thenReturn(true);
        Model selected = stubModel("selected");
        RuntimeContext context =
                RuntimeContext.builder().userId("test-user").sessionId("pinned-model").build();
        context.put(Model.class, selected);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(configured)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png"))
                        .build()) {
            String description = agent.getToolkit().getTool("read_file").getDescription();
            assertFalse(description.contains("read images ("), description);
            assertEquals(ToolResultState.ERROR, readTestImage(agent, context).getState());
            assertNotNull(agent.call("Read a file", context).block(Duration.ofSeconds(5)));
            verify(selected).stream(
                    anyList(),
                    argThat(
                            schemas ->
                                    schemas.stream()
                                            .anyMatch(
                                                    schema ->
                                                            "read_file".equals(schema.getName())
                                                                    && !schema.getDescription()
                                                                            .contains(
                                                                                    "read images"
                                                                                        + " ("))),
                    any());
        }
    }

    @Test
    void readFileDoesNotReturnNativeMediaThatTheFallbackCannotDeliver() throws Exception {
        Files.createDirectories(workspace);
        Files.write(workspace.resolve("test.png"), new byte[] {1});
        Model primary = stubModel("primary");
        when(primary.supportsToolResultMedia("image/png")).thenReturn(true);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(primary)
                        .fallbackModel(stubModel("fallback"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png"))
                        .build()) {
            String description = agent.getToolkit().getTool("read_file").getDescription();
            assertFalse(description.contains("read images ("), description);
            assertEquals(ToolResultState.ERROR, readTestImage(agent).getState());
        }
    }

    @Test
    void fallbackReadFileKeepsMediaCompatibleWithTheNextPrimaryRequest() throws Exception {
        Files.createDirectories(workspace);
        Files.write(workspace.resolve("test.png"), new byte[] {1});
        Model primary = stubModel("primary");
        Model fallback = stubModel("fallback");
        when(fallback.supportsToolResultMedia("image/png")).thenReturn(true);
        ToolUseBlock read =
                ToolUseBlock.builder()
                        .id("fallback-image")
                        .name("read_file")
                        .input(Map.of("path", "test.png"))
                        .build();
        var successes = new AtomicReference<List<Msg>>();
        var calls = new AtomicInteger();
        when(primary.stream(anyList(), anyList(), any()))
                .thenAnswer(
                        invocation -> {
                            if (calls.getAndIncrement() == 0) {
                                return Flux.error(new IllegalStateException("primary unavailable"));
                            }
                            successes.set(invocation.getArgument(0));
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("done")
                                                                    .build()))
                                            .build());
                        });
        var manifest = new AtomicReference<String>();
        when(fallback.stream(anyList(), anyList(), any()))
                .thenAnswer(
                        invocation -> {
                            manifest.set(readFileSchema(invocation.getArgument(1)));
                            return Flux.just(ChatResponse.builder().content(List.of(read)).build());
                        });
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(primary)
                        .fallbackModel(fallback)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png"))
                        .build()) {
            assertEquals(
                    "done",
                    agent.call("Read the image").block(Duration.ofSeconds(5)).getTextContent());
        }
        ToolResultBlock result =
                successes.get().stream()
                        .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(block -> read.getId().equals(block.getId()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, result.getState());
        assertFalse(manifest.get().contains("read images ("));
    }

    @Test
    void middlewareSelectedModelControlsReadFileSchemaAndResultInAgentLoop() throws Exception {
        Files.createDirectories(workspace);
        Files.write(workspace.resolve("test.png"), new byte[] {1});
        Model primary = stubModel("primary");
        when(primary.supportsToolResultMedia("image/png")).thenReturn(true);
        Model selected = stubModel("selected");
        ToolUseBlock read =
                ToolUseBlock.builder()
                        .id("requested-image")
                        .name("read_file")
                        .input(Map.of("path", "test.png"))
                        .build();
        List<ModelCallInput> requests = new CopyOnWriteArrayList<>();
        when(selected.stream(anyList(), anyList(), any()))
                .thenAnswer(
                        invocation -> {
                            boolean first = requests.isEmpty();
                            requests.add(
                                    new ModelCallInput(
                                            invocation.getArgument(0),
                                            invocation.getArgument(1),
                                            invocation.getArgument(2),
                                            selected));
                            return Flux.just(
                                    first
                                            ? ChatResponse.builder().content(List.of(read)).build()
                                            : ChatResponse.builder()
                                                    .content(
                                                            List.of(
                                                                    TextBlock.builder()
                                                                            .text("done")
                                                                            .build()))
                                                    .build());
                        });
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(primary)
                        .middleware(selectModel(selected))
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/png"))
                        .build()) {
            RuntimeContext ctx = RuntimeContext.builder().sessionId("middleware-model").build();
            assertEquals(
                    "done",
                    agent.call("Read the image", ctx)
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
        }
        assertEquals(2, requests.size());
        ToolResultBlock result =
                requests.get(1).messages().stream()
                        .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(block -> read.getId().equals(block.getId()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, result.getState());
        String description = readFileSchema(requests.get(0).tools());
        assertFalse(description.contains("read images ("), description);
    }

    @Test
    void toolSearchCatalogDoesNotAdvertiseUnprovenReadFileMedia() throws Exception {
        Files.createDirectories(workspace);
        Model primary = stubModel("primary");
        when(primary.supportsToolResultMedia("image/png")).thenReturn(true);
        when(primary.supportsToolResultMedia("application/pdf")).thenReturn(true);
        Model selected = stubModel("selected");
        ToolUseBlock search =
                ToolUseBlock.builder()
                        .id("find-read")
                        .name("tool_search")
                        .input(Map.of("query", "read_file"))
                        .build();
        when(selected.stream(anyList(), anyList(), any()))
                .thenReturn(
                        Flux.just(ChatResponse.builder().content(List.of(search)).build()),
                        Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("done").build()))
                                        .build()));
        Toolkit toolkit = new Toolkit();
        AtomicReference<String> catalogDescription = new AtomicReference<>();
        ToolSearchMiddleware toolSearch =
                new ToolSearchMiddleware(
                        toolkit,
                        request -> {
                            catalogDescription.set(readFileSchema(request.candidates()));
                            return Mono.just(
                                    new ToolSearchResult(List.of("read_file"), null, Map.of()));
                        },
                        Set.of(),
                        false);
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(primary)
                        .toolkit(toolkit)
                        .middleware(toolSearch)
                        .middleware(selectModel(selected))
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .modelInputTypes(List.of("image/png", "application/pdf"))
                        .build()) {
            RuntimeContext ctx = RuntimeContext.builder().sessionId("media-catalog").build();
            assertEquals(
                    "done",
                    agent.call("Find the read tool", ctx)
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
        }
        String description = catalogDescription.get();
        assertNotNull(description);
        assertFalse(description.contains("read images ("), description);
        assertFalse(description.contains("presented to you as a document"), description);
    }

    private static MiddlewareBase selectModel(Model model) {
        return new MiddlewareBase() {
            @Override
            public Set<ExtensionPoint> activePoints() {
                return Set.of(ExtensionPoint.ON_MODEL_CALL);
            }

            @Override
            public Flux<AgentEvent> onModelCall(
                    Agent agent,
                    RuntimeContext ctx,
                    ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                return next.apply(
                        new ModelCallInput(
                                input.messages(), input.tools(), input.options(), model));
            }
        };
    }

    private static String readFileSchema(List<ToolSchema> schemas) {
        return schemas.stream()
                .filter(schema -> "read_file".equals(schema.getName()))
                .findFirst()
                .orElseThrow()
                .getDescription();
    }

    private static String requestReadFileSchema(HarnessAgent agent, Model model, String sessionId) {
        AtomicReference<String> description = new AtomicReference<>();
        when(model.stream(anyList(), anyList(), any()))
                .thenAnswer(
                        invocation -> {
                            description.set(readFileSchema(invocation.getArgument(1)));
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("done")
                                                                    .build()))
                                            .build());
                        });
        RuntimeContext context = RuntimeContext.builder().sessionId(sessionId).build();
        assertEquals(
                "done",
                agent.call("Read a file", context).block(Duration.ofSeconds(5)).getTextContent());
        return description.get();
    }

    private static ToolResultBlock readTestImage(HarnessAgent agent) {
        return readTestImage(agent, RuntimeContext.empty());
    }

    private static ToolResultBlock readTestImage(HarnessAgent agent, RuntimeContext context) {
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("read-image")
                        .name("read_file")
                        .input(Map.of("path", "test.png"))
                        .build();
        return agent.getToolkit()
                .callTools(List.of(use), null, null, context)
                .block(Duration.ofSeconds(5))
                .get(0);
    }

    @Test
    void generalPurpose_mirrorDisableFilesystemTools() throws Exception {
        Files.createDirectories(workspace);
        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .disableFilesystemTools()
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());
        List<String> toolNames =
                child.getToolkit().getToolSchemas().stream().map(ToolSchema::getName).toList();
        assertFalse(toolNames.contains("read_file"), "disableFilesystemTools should be mirrored");
    }

    @Test
    void generalPurpose_mirrorCompactionConfig() throws Exception {
        Files.createDirectories(workspace);
        CompactionConfig cfg = CompactionConfig.builder().triggerMessages(5).build();
        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .compaction(cfg)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());
        assertNotNull(child.getCompactionHook(), "CompactionHook should be mirrored to GP child");
    }

    @Test
    void generalPurpose_honorsParentMemoryConfig() throws Exception {
        Files.createDirectories(workspace);
        Model model = stubModel("done");
        MemoryConfig memoryConfig =
                MemoryConfig.builder().flushTrigger(MemoryConfig.FlushTrigger.never()).build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(model)
                        .workspace(workspace)
                        .memory(memoryConfig)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        child.call(
                        userText("Remember this."),
                        RuntimeContext.builder().userId("user").sessionId("gp").build())
                .block();

        verify(model, times(1)).stream(anyList(), any(), any());
    }

    // =========================================================================
    // Multiple declarations → same definition workspace
    // =========================================================================

    @Test
    void multipleDeclarations_sameDefinitionWorkspace_bothResolveSamePath() throws Exception {
        Files.createDirectories(workspace);
        Path defWorkspace = workspace.resolve("defs/shared-def");
        Files.createDirectories(defWorkspace);
        Files.writeString(defWorkspace.resolve("AGENTS.md"), "shared definition");

        SubagentDeclaration decl1 =
                SubagentDeclaration.builder()
                        .name("agent-a")
                        .description("first alias")
                        .workspace(defWorkspace)
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .build();
        SubagentDeclaration decl2 =
                SubagentDeclaration.builder()
                        .name("agent-b")
                        .description("second alias")
                        .workspace(defWorkspace)
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagent(decl1)
                        .subagent(decl2)
                        .buildSubagentEntries(workspace);

        HarnessAgent childA =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "agent-a".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());
        HarnessAgent childB =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "agent-b".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        assertEquals(
                defWorkspace.normalize(), childA.getWorkspaceManager().getWorkspace().normalize());
        assertEquals(
                defWorkspace.normalize(),
                childB.getWorkspaceManager().getWorkspace().normalize(),
                "Both declarations point to the same definition workspace");
    }

    // =========================================================================
    // Tools allowlist
    // =========================================================================

    @Test
    void toolsAllowlist_filtersInheritedAndChildLocalTools() throws Exception {
        Files.createDirectories(workspace);

        Toolkit parentToolkit = new Toolkit();
        parentToolkit.registerAgentTool(mockAgentTool("parent_allowed"));
        parentToolkit.registerAgentTool(mockAgentTool("parent_denied"));

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("narrow")
                        .description("narrowed toolkit")
                        .inlineAgentsBody("Only read files.")
                        .tools(List.of("parent_allowed"))
                        .build();

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .toolkit(parentToolkit)
                        .workspace(workspace)
                        .enableLongTermMemory()
                        .subagent(decl)
                        .buildSubagentEntries(workspace);

        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "narrow".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());
        List<String> toolNames =
                child.getToolkit().getToolSchemas().stream().map(ToolSchema::getName).toList();
        assertTrue(
                toolNames.contains("parent_allowed"), "allowlisted inherited tool should remain");
        assertFalse(
                toolNames.contains("parent_denied"),
                "non-allowlisted inherited tool should be removed");
        assertFalse(
                toolNames.contains("read_file"),
                "child-local filesystem tools must respect the declared allowlist");
        assertFalse(
                toolNames.contains("memory_search"),
                "child-local memory tools must respect the declared allowlist");
    }

    // =========================================================================
    // Skills allowlist
    // =========================================================================

    @Test
    void skillsAllowlist_declarationWithSkills_setsSkillFilterOnChild() throws Exception {
        Files.createDirectories(workspace);

        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("narrow-skills")
                        .description("only allowed skills")
                        .inlineAgentsBody("Focus on allowed skills.")
                        .skills(List.of("allowed_skill"))
                        .build();

        assertEquals(List.of("allowed_skill"), decl.getSkills());

        SkillFilter filter = SkillFilter.only(decl.getSkills().toArray(new String[0]));
        assertTrue(filter.isAllowed("allowed_skill"), "allowlisted skill should pass");
        assertFalse(filter.isAllowed("denied_skill"), "non-allowlisted skill should be blocked");
    }

    @Test
    void skillsAllowlist_emptyList_defaultsToAll() {
        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("all-skills")
                        .description("inherits all skills")
                        .inlineAgentsBody("Use any skill.")
                        .build();

        assertTrue(decl.getSkills().isEmpty(), "no skills declared should yield empty list");
    }

    @Test
    void skillsAllowlist_nullSkills_defaultsToEmptyList() {
        SubagentDeclaration decl =
                SubagentDeclaration.builder()
                        .name("null-skills")
                        .description("null skills")
                        .inlineAgentsBody("body")
                        .skills(null)
                        .build();

        assertTrue(decl.getSkills().isEmpty(), "null skills should yield empty list");
    }

    // =========================================================================
    // interrupt — per-session delegation
    // =========================================================================

    @Test
    void interruptWithUserIdAndSessionIdTargetsOnlyThatSession() throws Exception {
        Files.createDirectories(workspace);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        String userId = "alice";
        String sessionId = "session-abc";
        agent.interrupt(userId, sessionId);
        RuntimeContext ctx = RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
        Msg reply =
                agent
                        .prepareCall(
                                List.of(new io.agentscope.core.message.UserMessage("hello")), ctx)
                        .stream()
                        .single()
                        .block();
        assertNotNull(reply);
        assertNotEquals(
                io.agentscope.core.message.GenerateReason.INTERRUPTED, reply.getGenerateReason());
    }

    @Test
    void interruptWithRuntimeContextDelegatesToReActAgent() throws Exception {
        Files.createDirectories(workspace);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        RuntimeContext ctx =
                RuntimeContext.builder().userId("bob").sessionId("session-ctx").build();
        agent.interrupt(ctx);
        Msg reply =
                agent
                        .prepareCall(
                                List.of(new io.agentscope.core.message.UserMessage("hello")), ctx)
                        .stream()
                        .single()
                        .block();
        assertNotNull(reply);
        assertNotEquals(
                io.agentscope.core.message.GenerateReason.INTERRUPTED, reply.getGenerateReason());
    }

    // =========================================================================
    // AgentSpecLoader — markdown declaration parsing
    // =========================================================================

    @Test
    void agentSpecLoader_markdownDeclaration_isolatedWithWorkspacePath() throws Exception {
        Files.createDirectories(workspace);
        Path defPath = workspace.resolve("defs/myagent");
        String markdown =
                """
                ---
                description: My agent description
                workspace:
                  mode: isolated
                  path: defs/myagent
                model: test-model
                maxIters: 7
                tools: [read_file, grep_files]
                ---
                """;
        SubagentDeclaration decl = AgentSpecLoader.parse(markdown, "my-agent", workspace);
        assertNotNull(decl);
        assertEquals("my-agent", decl.getName());
        assertEquals("My agent description", decl.getDescription());
        assertEquals(WorkspaceMode.ISOLATED, decl.getWorkspaceMode());
        assertEquals(defPath.normalize(), decl.getWorkspacePath().normalize());
        assertEquals("test-model", decl.getModel());
        assertEquals(7, decl.getMaxIters());
        assertEquals(List.of("read_file", "grep_files"), decl.getTools());
    }

    @Test
    void agentSpecLoader_markdownDeclaration_parsesSkillsAllowlist() throws Exception {
        Files.createDirectories(workspace);
        String markdown =
                """
                ---
                description: Agent with skills filter
                tools: [read_file]
                skills: [weather_lookup, code_review]
                ---
                """;
        SubagentDeclaration decl = AgentSpecLoader.parse(markdown, "filtered-agent", workspace);
        assertNotNull(decl);
        assertEquals(List.of("weather_lookup", "code_review"), decl.getSkills());
    }

    @Test
    void agentSpecLoader_markdownDeclaration_noSkills_returnsEmptyList() throws Exception {
        Files.createDirectories(workspace);
        String markdown =
                """
                ---
                description: Agent without skills
                ---
                """;
        SubagentDeclaration decl = AgentSpecLoader.parse(markdown, "no-skills", workspace);
        assertNotNull(decl);
        assertTrue(decl.getSkills().isEmpty(), "no skills declared should yield empty list");
    }

    @Test
    void agentSpecLoader_markdownDeclaration_sharedMode_noPath_inlineBody() throws Exception {
        Files.createDirectories(workspace);
        String markdown =
                """
                ---
                description: Inline shared agent
                workspace:
                  mode: shared
                ---

                You are the inline sysPrompt.
                """;
        SubagentDeclaration decl = AgentSpecLoader.parse(markdown, "inline-shared", null);
        assertNotNull(decl);
        assertEquals("inline-shared", decl.getName());
        assertEquals(WorkspaceMode.SHARED, decl.getWorkspaceMode());
        assertFalse(decl.hasDefinitionWorkspace());
        assertTrue(
                decl.getInlineAgentsBody().contains("inline sysPrompt"),
                "body should be inline agents body when no workspace.path");
    }

    // =========================================================================
    // Custom subagent factory — description (issue #1504)
    // =========================================================================

    @Test
    void customSubagentFactory_usesProvidedDescription() throws Exception {
        Files.createDirectories(workspace);
        Agent stub = mock(Agent.class);

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagentFactory(
                                "researcher",
                                "Performs deep web research and summarizes findings.",
                                name -> stub)
                        .buildSubagentEntries(workspace);

        SubagentEntry entry =
                entries.stream()
                        .filter(e -> "researcher".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                "Performs deep web research and summarizes findings.",
                entry.description(),
                "custom factory description should be exposed to the orchestrator");
    }

    @Test
    void customSubagentFactory_fallsBackToNameWhenDescriptionMissing() throws Exception {
        Files.createDirectories(workspace);
        Agent stub = mock(Agent.class);

        List<SubagentEntry> entries =
                HarnessAgent.builder()
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .subagentFactory("no-desc", name -> stub)
                        .subagentFactory("blank-desc", "   ", name -> stub)
                        .buildSubagentEntries(workspace);

        SubagentEntry noDesc =
                entries.stream().filter(e -> "no-desc".equals(e.name())).findFirst().orElseThrow();
        SubagentEntry blankDesc =
                entries.stream()
                        .filter(e -> "blank-desc".equals(e.name()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                "no-desc",
                noDesc.description(),
                "null description should fall back to the subagent name");
        assertEquals(
                "blank-desc",
                blankDesc.description(),
                "blank description should fall back to the subagent name");
    }

    private static Model stubModel(String assistantText) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        ChatResponse chunk =
                new ChatResponse(
                        "stub-id",
                        List.of(TextBlock.builder().text(assistantText).build()),
                        null,
                        Map.of(),
                        "stop");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(chunk));
        return model;
    }

    private static final class RecordingModel implements Model {

        private final List<List<Msg>> inputs = new CopyOnWriteArrayList<>();

        @Override
        public String getModelName() {
            return "recording-model";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            return Flux.just(
                    new ChatResponse(
                            "recording-model",
                            List.of(TextBlock.builder().text("done").build()),
                            null,
                            Map.of(),
                            "stop"));
        }

        List<List<Msg>> inputs() {
            return inputs;
        }
    }

    private static AgentTool mockAgentTool(String name) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.getName()).thenReturn(name);
        when(tool.getDescription()).thenReturn("mock tool " + name);
        when(tool.getParameters()).thenReturn(Map.of("type", "object", "properties", Map.of()));
        return tool;
    }

    @Test
    void repeatedFailureGuardIsInstalledByDefaultAndCanBeDisabled() {
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("guard")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();
        assertEquals(
                1,
                agent.getDelegate().getMiddlewares().stream()
                        .filter(RepeatedFailureGuard.class::isInstance)
                        .count());

        HarnessAgent disabled =
                HarnessAgent.builder()
                        .name("guard-off")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableRepeatedFailureGuard()
                        .build();
        assertTrue(
                disabled.getDelegate().getMiddlewares().stream()
                        .noneMatch(RepeatedFailureGuard.class::isInstance));
    }

    @Test
    void repeatedFailureGuardDisableFlagPropagatesToSubagents() {
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("guard-parent")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .disableRepeatedFailureGuard();
        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.builder().sessionId("parent").build());
        assertTrue(
                child.getDelegate().getMiddlewares().stream()
                        .noneMatch(RepeatedFailureGuard.class::isInstance));
    }

    @Test
    void maxIncompleteTaskContinuationsForwardsPreservesAcrossFromAndIsolatesSubagents() {
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("continuation-parent")
                        .model(stubModel("ok"))
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2);
        HarnessAgent parent = builder.build();
        assertEquals(2, parent.getMaxIncompleteTaskContinuations());
        assertEquals(2, parent.getDelegate().getMaxIncompleteTaskContinuations());

        HarnessAgent cloned =
                HarnessAgent.Builder.fromAgent(parent.getDelegate())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();
        assertEquals(2, cloned.getMaxIncompleteTaskContinuations());

        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(e -> "general-purpose".equals(e.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.builder().sessionId("parent").build());
        assertEquals(0, child.getMaxIncompleteTaskContinuations());

        // Plain ReActAgent wrapped via fromAgent(...) keeps todo_write in the copied toolkit and
        // must still fire incomplete-task continuation nudges at runtime.
        AtomicInteger plainCalls = new AtomicInteger();
        Model scriptedPlainModel =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "plain-from-agent-model";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int n = plainCalls.incrementAndGet();
                        if (n == 1) {
                            return Flux.just(
                                    new ChatResponse(
                                            "c1",
                                            List.of(
                                                    ToolUseBlock.builder()
                                                            .id("todo-1")
                                                            .name("todo_write")
                                                            .input(
                                                                    Map.of(
                                                                            "todos",
                                                                            List.of(
                                                                                    Map.of(
                                                                                            "content",
                                                                                            "step 1",
                                                                                            "status",
                                                                                            "in_progress"),
                                                                                    Map.of(
                                                                                            "content",
                                                                                            "step 2",
                                                                                            "status",
                                                                                            "pending"))))
                                                            .build()),
                                            null,
                                            Map.of(),
                                            "tool_calls"));
                        }
                        if (n == 2) {
                            return Flux.just(
                                    new ChatResponse(
                                            "c2",
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("step 1 done, continuing...")
                                                            .build()),
                                            null,
                                            Map.of(),
                                            "stop"));
                        }
                        if (n == 3) {
                            return Flux.just(
                                    new ChatResponse(
                                            "c3",
                                            List.of(
                                                    ToolUseBlock.builder()
                                                            .id("todo-2")
                                                            .name("todo_write")
                                                            .input(
                                                                    Map.of(
                                                                            "todos",
                                                                            List.of(
                                                                                    Map.of(
                                                                                            "content",
                                                                                            "step 1",
                                                                                            "status",
                                                                                            "completed"),
                                                                                    Map.of(
                                                                                            "content",
                                                                                            "step 2",
                                                                                            "status",
                                                                                            "completed"))))
                                                            .build()),
                                            null,
                                            Map.of(),
                                            "tool_calls"));
                        }
                        return Flux.just(
                                new ChatResponse(
                                        "c4",
                                        List.of(TextBlock.builder().text("all finished").build()),
                                        null,
                                        Map.of(),
                                        "stop"));
                    }
                };
        ReActAgent plainSource =
                ReActAgent.builder()
                        .name("plain-source")
                        .model(scriptedPlainModel)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .build();
        try (HarnessAgent wrappedPlain =
                HarnessAgent.Builder.fromAgent(plainSource)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableSubagents()
                        .disableCompaction()
                        .build()) {
            assertEquals(2, wrappedPlain.getMaxIncompleteTaskContinuations());
            Msg reply =
                    wrappedPlain
                            .call(
                                    userText("run plain wrapped"),
                                    RuntimeContext.builder().sessionId("plain-wrapped").build())
                            .block(Duration.ofSeconds(10));
            assertNotNull(reply);
            assertEquals("all finished", reply.getTextContent());
            assertEquals(4, plainCalls.get());
        } finally {
            plainSource.close();
        }
    }
}
