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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.tools.ToolsConfig;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@HarnessQuiescence
class HarnessAgentProgressiveToolLoadingTest {

    @TempDir Path workspace;

    @Test
    void progressiveLoadingDisabledByDefault() {
        try (HarnessAgent agent = buildAgent(HarnessAgent.builder())) {
            Toolkit toolkit = agent.getToolkit();

            assertTrue(toolNames(toolkit).contains("read_file"));
            assertTrue(toolNames(toolkit).contains("web_search"));
            assertTrue(toolNames(toolkit).contains("thread_search"));
            assertNull(toolkit.getToolGroup("workspace_files"));
            assertNull(toolkit.getTool("reset_equipped_tools"));
        }
    }

    @Test
    void progressiveLoadingGroupsAndInitiallyHidesOptionalBuiltins() {
        try (HarnessAgent agent =
                buildAgent(
                        HarnessAgent.builder()
                                .enableLongTermMemory()
                                .enableProgressiveToolLoading())) {
            Toolkit toolkit = agent.getToolkit();
            Set<String> visible = toolNames(toolkit);

            assertNotNull(toolkit.getToolGroup("workspace_files"));
            assertNotNull(toolkit.getToolGroup("subagents"));
            assertNotNull(toolkit.getToolGroup("thread_history"));
            assertNotNull(toolkit.getToolGroup("web"));
            assertFalse(visible.contains("read_file"));
            assertFalse(visible.contains("agent_spawn"));
            assertFalse(visible.contains("thread_search"));
            assertFalse(visible.contains("thread_list"));
            assertFalse(visible.contains("thread_history"));
            assertFalse(visible.contains("web_search"));
            assertTrue(visible.contains("memory_search"));
            assertTrue(visible.contains("reset_equipped_tools"));

            assertTrue(toolkit.getToolGroup("workspace_files").getTools().contains("read_file"));
            assertTrue(toolkit.getToolGroup("subagents").getTools().contains("agent_spawn"));
            assertEquals(
                    Set.of("thread_search", "thread_list", "thread_history"),
                    toolkit.getToolGroup("thread_history").getTools());
            assertEquals(Set.of("web_fetch", "web_search"), toolkit.getToolGroup("web").getTools());
        }
    }

    @Test
    void activeGroupMakesItsToolsVisible() {
        try (HarnessAgent agent =
                buildAgent(HarnessAgent.builder().enableProgressiveToolLoading())) {
            Toolkit toolkit = agent.getToolkit();

            Set<String> visibleWithWeb = toolNames(toolkit, List.of("web"));

            assertTrue(visibleWithWeb.contains("web_fetch"));
            assertTrue(visibleWithWeb.contains("web_search"));
            assertFalse(visibleWithWeb.contains("read_file"));
        }
    }

    @Test
    void disabledAndDeniedFamiliesDoNotCreateEmptyGroups() {
        ToolsConfig config = new ToolsConfig();
        config.setDeny(List.of("web_fetch", "web_search", "wait_async_results"));

        try (HarnessAgent agent =
                buildAgent(
                        HarnessAgent.builder()
                                .enableProgressiveToolLoading()
                                .disableFilesystemTools()
                                .disableSubagents()
                                .toolsConfig(config))) {
            Toolkit toolkit = agent.getToolkit();

            assertNull(toolkit.getToolGroup("workspace_files"));
            assertNull(toolkit.getToolGroup("subagents"));
            assertNull(toolkit.getToolGroup("web"));
            assertNotNull(toolkit.getToolGroup("thread_history"));
            assertEquals(
                    Set.of("thread_history"),
                    metaGroupEnum(toolkit.getTool("reset_equipped_tools").getParameters()));
        }
    }

    @Test
    void booleanOverloadCanKeepLegacyVisibility() {
        try (HarnessAgent agent =
                buildAgent(HarnessAgent.builder().enableProgressiveToolLoading(false))) {
            Toolkit toolkit = agent.getToolkit();

            assertTrue(toolNames(toolkit).contains("read_file"));
            assertTrue(toolNames(toolkit).contains("web_search"));
            assertNull(toolkit.getToolGroup("workspace_files"));
            assertNull(toolkit.getToolGroup("subagents"));
            assertNull(toolkit.getToolGroup("thread_history"));
            assertNull(toolkit.getToolGroup("web"));
            assertNull(toolkit.getTool("reset_equipped_tools"));
        }
    }

    @Test
    void fromAgentPreservesProgressiveLoadingWhenFilteringBuiltins() {
        try (HarnessAgent source =
                        buildAgent(
                                HarnessAgent.builder()
                                        .enableLongTermMemory()
                                        .enableProgressiveToolLoading());
                HarnessAgent copied =
                        buildAgent(
                                HarnessAgent.Builder.fromAgent(source.getDelegate())
                                        .disableWebTools())) {
            Toolkit toolkit = copied.getToolkit();

            assertNotNull(toolkit.getToolGroup("workspace_files"));
            assertNotNull(toolkit.getToolGroup("subagents"));
            assertNotNull(toolkit.getToolGroup("thread_history"));
            assertNull(toolkit.getToolGroup("web"));
            assertFalse(toolNames(toolkit).contains("read_file"));
            assertFalse(toolNames(toolkit).contains("web_search"));
            assertTrue(toolNames(toolkit).contains("memory_search"));
            assertNotNull(toolkit.getTool("reset_equipped_tools"));
        }
    }

    @Test
    void fromAgentAllowsProgressiveLoadingToBeEnabledAgain() {
        try (HarnessAgent source =
                        buildAgent(HarnessAgent.builder().enableProgressiveToolLoading());
                HarnessAgent copied =
                        buildAgent(
                                HarnessAgent.Builder.fromAgent(source.getDelegate())
                                        .enableProgressiveToolLoading())) {
            assertNotNull(copied.getToolkit().getToolGroup("workspace_files"));
            assertFalse(toolNames(copied.getToolkit()).contains("read_file"));
        }
    }

    @Test
    void sameNamedCustomToolIsNotGroupedWhenBuiltinFamilyIsDisabled() {
        Toolkit customToolkit = new Toolkit();
        AgentTool customWebSearch = customTool("web_search");
        customToolkit.registerAgentTool(customWebSearch);

        try (HarnessAgent agent =
                buildAgent(
                        HarnessAgent.builder()
                                .toolkit(customToolkit)
                                .disableWebTools()
                                .enableProgressiveToolLoading())) {
            Toolkit toolkit = agent.getToolkit();

            assertEquals(customWebSearch, toolkit.getTool("web_search"));
            assertTrue(toolNames(toolkit).contains("web_search"));
            assertNull(toolkit.getToolGroup("web"));
        }
    }

    @Test
    void replacementToolIsNotGroupedAsTheBuiltinItOverrode() {
        Toolkit toolkit = new Toolkit();
        AgentTool builtinWebSearch = customTool("web_search");
        AgentTool builtinWebFetch = customTool("web_fetch");
        toolkit.registerAgentTool(builtinWebSearch);
        toolkit.registerAgentTool(builtinWebFetch);
        Map<String, AgentTool> builtins =
                new LinkedHashMap<>(
                        Map.of("web_search", builtinWebSearch, "web_fetch", builtinWebFetch));
        AgentTool replacementWebSearch = customTool("web_search");
        toolkit.replaceAgentTool(replacementWebSearch);

        HarnessBuiltinToolGroups.apply(toolkit, builtins);

        assertEquals(replacementWebSearch, toolkit.getTool("web_search"));
        assertTrue(toolNames(toolkit).contains("web_search"));
        assertEquals(Set.of("web_fetch"), toolkit.getToolGroup("web").getTools());
    }

    @Test
    void progressiveBuiltinCannotRetainPreexistingGroupMembership() {
        Toolkit toolkit = new Toolkit();
        AgentTool builtinReadFile = customTool("read_file");
        toolkit.registerAgentTool(builtinReadFile);
        toolkit.createToolGroup("custom_files", "Custom file tools", true);
        toolkit.addToolToGroup("custom_files", "read_file");

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                HarnessBuiltinToolGroups.apply(
                                        toolkit, Map.of("read_file", builtinReadFile)));

        assertTrue(error.getMessage().contains("read_file"));
        assertTrue(error.getMessage().contains("already belongs to a tool group"));
    }

    @Test
    void alwaysVisibleBuiltinMayRetainPreexistingGroupMembership() {
        Toolkit toolkit = new Toolkit();
        AgentTool builtinMemorySearch = customTool("memory_search");
        toolkit.registerAgentTool(builtinMemorySearch);
        toolkit.createToolGroup("memory", "Memory tools", true);
        toolkit.addToolToGroup("memory", "memory_search");

        HarnessBuiltinToolGroups.apply(toolkit, Map.of("memory_search", builtinMemorySearch));

        assertEquals(Set.of("memory_search"), toolkit.getToolGroup("memory").getTools());
        assertNull(toolkit.getToolGroup("workspace_files"));
        assertNull(toolkit.getToolGroup("subagents"));
        assertNull(toolkit.getToolGroup("thread_history"));
        assertNull(toolkit.getToolGroup("web"));
    }

    @Test
    void progressiveGroupNamesAreReserved() {
        Toolkit customToolkit = new Toolkit();
        customToolkit.createToolGroup("web", "Application web tools", true);

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                buildAgent(
                                                HarnessAgent.builder()
                                                        .toolkit(customToolkit)
                                                        .disableWebTools()
                                                        .enableProgressiveToolLoading())
                                        .close());

        assertTrue(error.getMessage().contains("Tool group 'web'"));
        assertTrue(error.getMessage().contains("reserved"));
    }

    @Test
    void runtimeActivationPersistsRepeatsSwitchesAndIsolatesSessions() throws Exception {
        java.nio.file.Files.writeString(workspace.resolve("probe.txt"), "runtime-marker");
        List<List<ToolSchema>> schemas = new java.util.ArrayList<>();
        List<io.agentscope.core.message.Msg> observed = new java.util.ArrayList<>();
        Model model =
                scriptedModel(
                        schemas,
                        observed,
                        activate("workspace_files"),
                        toolCall("read_file", Map.of("path", "probe.txt")),
                        stop(),
                        stop(),
                        stop(),
                        activate("workspace_files", "workspace_files"),
                        stop(),
                        activate("web"),
                        stop(),
                        activate(),
                        stop(),
                        stop());
        try (HarnessAgent agent = runtimeAgent(HarnessAgent.builder(), model)) {
            assertEquals(List.of(), agent.getToolkit().getActiveGroups());
            run(agent, "A");
            assertHidden(schemas.get(0), "read_file", "web_fetch");
            assertTrue(names(schemas.get(1)).contains("read_file"));
            assertHidden(schemas.get(1), "web_fetch", "agent_spawn", "thread_search");
            assertTrue(
                    observed.stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(r -> "read_file".equals(r.getName()))
                            .flatMap(r -> r.getOutput().stream())
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .anyMatch(t -> t.getText().contains("runtime-marker")));
            run(agent, "B");
            assertHidden(schemas.get(3), "read_file", "web_fetch");
            run(agent, "A");
            assertEquals(schemaJson(schemas.get(2)), schemaJson(schemas.get(4)));
            run(agent, "A");
            assertEquals(schemaJson(schemas.get(4)), schemaJson(schemas.get(6)));
            run(agent, "A");
            assertTrue(names(schemas.get(8)).contains("web_fetch"));
            assertHidden(schemas.get(8), "read_file");
            run(agent, "A");
            assertEquals(schemaJson(schemas.get(0)), schemaJson(schemas.get(10)));
            run(agent, "B");
            assertEquals(schemaJson(schemas.get(0)), schemaJson(schemas.get(11)));
        }
    }

    @Test
    void runtimeActivationCannotRestoreDisabledOrDeniedTools() {
        ToolsConfig config = new ToolsConfig();
        config.setDeny(List.of("write_file"));
        List<List<ToolSchema>> schemas = new java.util.ArrayList<>();
        Model model =
                scriptedModel(
                        schemas,
                        new java.util.ArrayList<>(),
                        activate("web"),
                        stop(),
                        activate("workspace_files"),
                        stop());
        try (HarnessAgent agent =
                runtimeAgent(HarnessAgent.builder().disableWebTools().toolsConfig(config), model)) {
            run(agent, "A");
            assertEquals(schemaJson(schemas.get(0)), schemaJson(schemas.get(1)));
            assertHidden(schemas.get(1), "web_fetch", "web_search", "read_file");
            run(agent, "A");
            assertTrue(names(schemas.get(3)).contains("read_file"));
            assertHidden(schemas.get(3), "write_file", "web_fetch", "web_search");
        }
    }

    @Test
    void bothLocalSubagentFactoriesInheritLoadingAndCanActivateAtRuntime() throws Exception {
        java.nio.file.Files.writeString(
                workspace.resolve("child-probe.txt"), "child-runtime-marker");
        for (String childName : List.of("general-purpose", "declared-worker")) {
            List<List<ToolSchema>> schemas = new java.util.ArrayList<>();
            List<io.agentscope.core.message.Msg> observed = new java.util.ArrayList<>();
            Model model =
                    scriptedModel(
                            schemas,
                            observed,
                            activate("workspace_files"),
                            toolCall("read_file", Map.of("path", "child-probe.txt")),
                            stop(),
                            stop());
            var declaration =
                    io.agentscope.harness.agent.subagent.SubagentDeclaration.builder()
                            .name("declared-worker")
                            .description("offline worker")
                            .workspaceMode(
                                    io.agentscope.harness.agent.subagent.WorkspaceMode.SHARED)
                            .inlineAgentsBody("Read the requested fixture.")
                            .build();
            var entries =
                    HarnessAgent.builder()
                            .name("parent")
                            .disableMemoryHooks()
                            .model(model)
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .disableWebTools()
                            .enableProgressiveToolLoading()
                            .stateStore(new InMemoryAgentStateStore())
                            .subagent(declaration)
                            .buildSubagentEntries(workspace);
            try (HarnessAgent child =
                    (HarnessAgent)
                            entries.stream()
                                    .filter(e -> childName.equals(e.name()))
                                    .findFirst()
                                    .orElseThrow()
                                    .factory()
                                    .create(io.agentscope.core.agent.RuntimeContext.empty())) {
                run(child, "child-A");
                assertHidden(schemas.get(0), "read_file", "web_fetch");
                assertTrue(names(schemas.get(1)).contains("read_file"));
                assertHidden(schemas.get(1), "web_fetch");
                assertTrue(
                        observed.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .filter(r -> "read_file".equals(r.getName()))
                                .flatMap(r -> r.getOutput().stream())
                                .filter(TextBlock.class::isInstance)
                                .map(TextBlock.class::cast)
                                .anyMatch(t -> t.getText().contains("child-runtime-marker")),
                        childName);
                run(child, "child-B");
                assertHidden(schemas.get(3), "read_file", "web_fetch");
            }
        }
    }

    private HarnessAgent runtimeAgent(HarnessAgent.Builder builder, Model model) {
        return builder.disableMemoryHooks()
                .name("runtime-progressive")
                .model(model)
                .workspace(workspace)
                .abstractFilesystem(new LocalFilesystem(workspace))
                .stateStore(new InMemoryAgentStateStore())
                .enableProgressiveToolLoading()
                .build();
    }

    private static void run(HarnessAgent agent, String session) {
        assertNotNull(
                agent.call(
                                "continue",
                                io.agentscope.core.agent.RuntimeContext.builder()
                                        .userId("user")
                                        .sessionId(session)
                                        .build())
                        .block(java.time.Duration.ofSeconds(10)));
    }

    // Compare ordered schema values, not ToolSchema object identity. A stable activation set
    // should preserve this prefix; switching groups is an intentional prefix change.
    private static String schemaJson(List<ToolSchema> schemas) {
        return io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(schemas);
    }

    private static Set<String> names(List<ToolSchema> schemas) {
        return schemas.stream()
                .map(ToolSchema::getName)
                .collect(java.util.stream.Collectors.toSet());
    }

    private static void assertHidden(List<ToolSchema> schemas, String... tools) {
        Set<String> visible = names(schemas);
        for (String tool : tools)
            assertFalse(visible.contains(tool), tool + " visible in " + visible);
    }

    private static ChatResponse activate(String... groups) {
        return toolCall("reset_equipped_tools", Map.of("to_activate", List.of(groups)));
    }

    private static ChatResponse toolCall(String name, Map<String, Object> input) {
        return new ChatResponse(
                "response",
                List.of(
                        io.agentscope.core.message.ToolUseBlock.builder()
                                .id(java.util.UUID.randomUUID().toString())
                                .name(name)
                                .input(input)
                                .content(
                                        io.agentscope.core.util.JsonUtils.getJsonCodec()
                                                .toJson(input))
                                .build()),
                null,
                Map.of(),
                "tool_use");
    }

    private static ChatResponse stop() {
        return new ChatResponse(
                "stop", List.of(TextBlock.builder().text("done").build()), null, Map.of(), "stop");
    }

    private static Model scriptedModel(
            List<List<ToolSchema>> schemas,
            List<io.agentscope.core.message.Msg> observed,
            ChatResponse... responses) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("offline-script");
        java.util.concurrent.atomic.AtomicInteger step =
                new java.util.concurrent.atomic.AtomicInteger();
        when(model.stream(anyList(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            List<ToolSchema> tools = invocation.getArgument(1);
                            schemas.add(List.copyOf(tools));
                            observed.addAll(
                                    invocation.<List<io.agentscope.core.message.Msg>>getArgument(
                                            0));
                            int index = step.getAndIncrement();
                            assertTrue(index < responses.length, "Unexpected extra reasoning step");
                            return Flux.just(responses[index]);
                        });
        return model;
    }

    private HarnessAgent buildAgent(HarnessAgent.Builder builder) {
        return builder.name("progressive-tools-test")
                .model(stubModel())
                .workspace(workspace)
                .abstractFilesystem(new LocalFilesystem(workspace))
                .build();
    }

    private static Set<String> toolNames(Toolkit toolkit) {
        return toolNames(toolkit, List.of());
    }

    private static Set<String> toolNames(Toolkit toolkit, List<String> activeGroups) {
        return toolkit.getToolSchemas(activeGroups).stream()
                .map(ToolSchema::getName)
                .collect(java.util.stream.Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private static Set<String> metaGroupEnum(Map<String, Object> parameters) {
        Map<String, Object> properties = (Map<String, Object>) parameters.get("properties");
        Map<String, Object> toActivate = (Map<String, Object>) properties.get("to_activate");
        Map<String, Object> items = (Map<String, Object>) toActivate.get("items");
        return Set.copyOf((List<String>) items.get("enum"));
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        ChatResponse chunk =
                new ChatResponse(
                        "stub-id",
                        List.of(TextBlock.builder().text("ok").build()),
                        null,
                        Map.of(),
                        "stop");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(chunk));
        return model;
    }

    private static AgentTool customTool(String name) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return "Custom tool";
            }

            @Override
            public Map<String, Object> getParameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.empty();
            }
        };
    }
}
