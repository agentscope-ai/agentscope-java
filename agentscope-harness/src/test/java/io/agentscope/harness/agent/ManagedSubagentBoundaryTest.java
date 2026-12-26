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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.tools.ToolsConfig;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

class ManagedSubagentBoundaryTest {
    @TempDir Path workspace;

    @Test
    void declarationFiltersAutoRegisteredToolsAsWellAsInheritedTools() {
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec());
        var declaration =
                SubagentDeclaration.builder()
                        .name("reader")
                        .description("read only")
                        .inlineAgentsBody("read only")
                        .tools(List.of("read_file"))
                        .build();
        var child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildDeclaredFactory(
                                        parent, declaration, workspace, null)
                                .create(
                                        RuntimeContext.builder()
                                                .userId("alice")
                                                .sessionId("session")
                                                .build());
        Assertions.assertEquals(java.util.Set.of("read_file"), child.getToolkit().getToolNames());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothFactoriesInheritDisabledWebToolsWithoutChangingOtherCapabilities(boolean declared) {
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec())
                        .disableDefaultWorkspaceSkills();
        var declaration =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("worker")
                        .inlineAgentsBody("work")
                        .build();
        var enabledFactory =
                declared
                        ? HarnessAgentBuilderSupport.buildDeclaredFactory(
                                parent, declaration, workspace, null)
                        : HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                parent, workspace, null);
        parent.disableWebTools();
        var disabledFactory =
                declared
                        ? HarnessAgentBuilderSupport.buildDeclaredFactory(
                                parent, declaration, workspace, null)
                        : HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                parent, workspace, null);
        try (var enabled = (HarnessAgent) enabledFactory.create(RuntimeContext.empty());
                var disabled = (HarnessAgent) disabledFactory.create(RuntimeContext.empty())) {
            var enabledNames = enabled.getToolkit().getToolNames();
            var disabledNames = disabled.getToolkit().getToolNames();
            Assertions.assertTrue(enabledNames.containsAll(Set.of("web_fetch", "web_search")));
            var expected = new HashSet<>(enabledNames);
            expected.removeAll(Set.of("web_fetch", "web_search"));
            Assertions.assertEquals(expected, disabledNames);
            Assertions.assertTrue(disabledNames.containsAll(Set.of("read_file", "execute")));
        }
    }

    @Test
    void explicitChildWebAllowCannotExpandParentDisable() {
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec())
                        .disableWebTools();
        var declaration =
                SubagentDeclaration.builder()
                        .name("reader")
                        .description("reader")
                        .inlineAgentsBody("read")
                        .tools(List.of("web_fetch", "web_search", "read_file"))
                        .build();
        var factory =
                HarnessAgentBuilderSupport.buildDeclaredFactory(
                        parent, declaration, workspace, null);
        try (var child = (HarnessAgent) factory.create(RuntimeContext.empty())) {
            Assertions.assertEquals(Set.of("read_file"), child.getToolkit().getToolNames());
        }
    }

    @Test
    void childCannotReenableParentDeniedTool() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("execute"));
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .toolsConfig(cfg)
                        .filesystem(new LocalFilesystemSpec());
        var declaration =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("worker")
                        .inlineAgentsBody("work")
                        .tools(List.of("execute"))
                        .build();
        var child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildDeclaredFactory(
                                        parent, declaration, workspace, null)
                                .create(RuntimeContext.empty());
        Assertions.assertTrue(child.getToolkit().getToolNames().isEmpty());
    }

    @Test
    void declaredSubagentDoesNotInstallRejectedHookTools() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("execute"));
        AgentTool executeTool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "execute";
                    }

                    @Override
                    public String getDescription() {
                        return "parent-denied tool contributed by a hook";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of(
                                "type", "object",
                                "properties", Map.of(),
                                "required", List.of());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(ToolResultBlock.text("ok"));
                    }
                };
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        return Mono.just(event);
                    }

                    @Override
                    public List<Object> tools() {
                        return List.of(executeTool);
                    }
                };
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec())
                        .toolsConfig(cfg)
                        .hook(hook);
        var declaration =
                SubagentDeclaration.builder()
                        .name("reader")
                        .description("read only")
                        .inlineAgentsBody("read only")
                        .tools(List.of("read_file"))
                        .build();
        var child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildDeclaredFactory(
                                        parent, declaration, workspace, null)
                                .create(RuntimeContext.empty());
        Set<String> names = child.getToolkit().getToolNames();
        Assertions.assertFalse(
                names.contains("execute"),
                "declared child must not install hook tools outside the declaration policy");
        Assertions.assertTrue(names.contains("read_file"));
    }

    @Test
    void declaredSubagentInheritsParentHooks() {
        Hook hook = Mockito.mock(Hook.class);
        var parent =
                HarnessAgent.builder()
                        .model(Mockito.mock(Model.class))
                        .workspace(workspace)
                        .filesystem(new LocalFilesystemSpec())
                        .hook(hook);
        var declaration =
                SubagentDeclaration.builder()
                        .name("reader")
                        .description("read only")
                        .inlineAgentsBody("read only")
                        .build();
        var child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildDeclaredFactory(
                                        parent, declaration, workspace, null)
                                .create(RuntimeContext.empty());
        Assertions.assertTrue(
                child.getDelegate().getHooks().contains(hook),
                "declared subagent should inherit the parent agent's hooks");
    }

    @Test
    void declaredSubagentInstallsHookToolInsideDeclarationAllowlist() {
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().hook(hook);
        var declaration = declaration("reader").tools(List.of("read_file", "hook_extra")).build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Set<String> names = child.getToolkit().getToolNames();
        Assertions.assertTrue(
                names.contains("hook_extra"),
                "a hook tool inside the declaration allowlist must be installed");
        Assertions.assertTrue(names.contains("read_file"));
    }

    @Test
    void declaredSubagentDropsHookToolOutsideDeclarationAllowlist() {
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().hook(hook);
        var declaration = declaration("reader").tools(List.of("read_file")).build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Assertions.assertFalse(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "a hook tool outside the declaration allowlist must be dropped");
        Assertions.assertTrue(child.getToolkit().getToolNames().contains("read_file"));
    }

    @Test
    void declaredSubagentAppliesParentDenyWithoutDeclarationAllowlist() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("hook_extra"));
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().toolsConfig(cfg).hook(hook);
        var declaration = declaration("reader").build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Assertions.assertFalse(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "parent deny must apply to hook tools even without a declaration allowlist");
    }

    @Test
    void declaredSubagentDropsHookToolDeniedByParentEvenWhenDeclared() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("hook_extra"));
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().toolsConfig(cfg).hook(hook);
        var declaration = declaration("reader").tools(List.of("read_file", "hook_extra")).build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Assertions.assertFalse(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "the declaration allowlist must not override the parent's deny list");
    }

    @Test
    void declaredSubagentInstallsHookToolsWhenNoToolPolicy() {
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().hook(hook);
        var declaration = declaration("reader").build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Assertions.assertTrue(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "hook tools register normally when no tool policy applies");
    }

    @Test
    void declaredSubagentFiltersAnnotatedHookToolsByResolvedName() {
        Hook hook = hookContributing(new AnnotatedHookTools());
        var parent = parentBuilder().hook(hook);
        var declaration =
                declaration("reader").tools(List.of("read_file", "hook_pojo_allowed")).build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Set<String> names = child.getToolkit().getToolNames();
        Assertions.assertTrue(names.contains("hook_pojo_allowed"));
        Assertions.assertFalse(
                names.contains("hook_pojo_denied"),
                "annotated hook tools must be filtered by their resolved @Tool name");
    }

    @Test
    void declaredSubagentFiltersEachHookIndependently() {
        Hook keep = hookContributing(tool("hook_keep"));
        Hook drop = hookContributing(tool("hook_drop"));
        var parent = parentBuilder().hook(keep).hook(drop);
        var declaration = declaration("reader").tools(List.of("read_file", "hook_keep")).build();

        HarnessAgent child = buildDeclared(parent, declaration);

        Set<String> names = child.getToolkit().getToolNames();
        Assertions.assertTrue(names.contains("hook_keep"));
        Assertions.assertFalse(names.contains("hook_drop"));
    }

    @Test
    void generalPurposeSubagentStillInstallsHookTools() {
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().hook(hook);

        HarnessAgent child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                        parent, workspace, null)
                                .create(RuntimeContext.empty());

        Assertions.assertTrue(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "hook tool filtering must not change the general-purpose subagent path");
    }

    @Test
    void generalPurposeSubagentDropsDeniedHookTool() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("hook_extra"));
        Hook hook = hookContributing(tool("hook_extra"));
        var parent = parentBuilder().toolsConfig(cfg).hook(hook);

        HarnessAgent child =
                (HarnessAgent)
                        HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                        parent, workspace, null)
                                .create(RuntimeContext.empty());

        Assertions.assertFalse(
                child.getToolkit().getToolNames().contains("hook_extra"),
                "general-purpose must not re-enable a parent-denied hook tool");
    }

    @Test
    void rootAgentDropsDeniedHookTool() {
        var cfg = new ToolsConfig();
        cfg.setDeny(List.of("hook_extra"));
        Hook hook = hookContributing(tool("hook_extra"));

        HarnessAgent root = parentBuilder().toolsConfig(cfg).hook(hook).build();

        Assertions.assertFalse(
                root.getToolkit().getToolNames().contains("hook_extra"),
                "the root agent must not install a hook tool the effective policy denies");
    }

    private HarnessAgent.Builder parentBuilder() {
        return HarnessAgent.builder()
                .model(Mockito.mock(Model.class))
                .workspace(workspace)
                .filesystem(new LocalFilesystemSpec());
    }

    private HarnessAgent buildDeclared(
            HarnessAgent.Builder parent, SubagentDeclaration declaration) {
        return (HarnessAgent)
                HarnessAgentBuilderSupport.buildDeclaredFactory(
                                parent, declaration, workspace, null)
                        .create(RuntimeContext.empty());
    }

    private static SubagentDeclaration.Builder declaration(String name) {
        return SubagentDeclaration.builder()
                .name(name)
                .description(name + " subagent")
                .inlineAgentsBody(name + " body");
    }

    private static Hook hookContributing(Object... contributions) {
        return new Hook() {
            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                return Mono.just(event);
            }

            @Override
            public List<Object> tools() {
                return List.of(contributions);
            }
        };
    }

    private static AgentTool tool(String name) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return name + " tool";
            }

            @Override
            public Map<String, Object> getParameters() {
                return Map.of("type", "object", "properties", Map.of(), "required", List.of());
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.just(ToolResultBlock.text("ok"));
            }
        };
    }

    static class AnnotatedHookTools {
        @Tool(name = "hook_pojo_allowed")
        public String allowed() {
            return "ok";
        }

        @Tool(name = "hook_pojo_denied")
        public String denied() {
            return "ok";
        }
    }
}
