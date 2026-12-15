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
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.skill.runtime.ShellPathPolicy;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/**
 * The workspace capability probes must see through the routing wrappers the builder adds: a
 * routed workspace that can execute commands must still report a shell.
 */
class HarnessAgentFilesystemRoutesShellTest {

    @TempDir Path workspace;

    @Test
    void withFilesystemRoutes_keepsTheSandboxShell() throws Exception {
        SandboxBackedFilesystem sandbox = new SandboxBackedFilesystem();
        Path store = Files.createDirectories(workspace.resolve("stores"));

        AbstractFilesystem routed =
                HarnessAgent.withFilesystemRoutes(
                        sandbox, Map.of("memory-stores", new LocalFilesystem(store)));

        RoutedSandboxFilesystem wrapper = assertInstanceOf(RoutedSandboxFilesystem.class, routed);
        assertSame(sandbox, wrapper.primary());
        assertInstanceOf(AbstractSandboxFilesystem.class, routed);
    }

    @Test
    void withFilesystemRoutes_usesCompositeForOtherPrimaries() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("stores"));
        AbstractFilesystem primary = new LocalFilesystem(workspace);

        AbstractFilesystem routed =
                HarnessAgent.withFilesystemRoutes(
                        primary, Map.of("memory-stores", new LocalFilesystem(store)));

        assertInstanceOf(CompositeFilesystem.class, routed);
    }

    @Test
    void withFilesystemRoutes_keepsHostShellOverlaysUnwrapped() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("stores"));
        AbstractFilesystem overlay =
                OverlayFilesystem.of(
                        new LocalFilesystemWithShell(workspace), new LocalFilesystem(store));

        AbstractFilesystem routed =
                HarnessAgent.withFilesystemRoutes(
                        overlay, Map.of("memory-stores", new LocalFilesystem(store)));

        // Host shell behind a sandbox marker: routing it would read host paths as /workspace ones.
        assertInstanceOf(CompositeFilesystem.class, routed);
        assertEquals(
                ShellPathPolicy.Mode.LOCAL_WITH_SHELL,
                HarnessAgent.skillShellPolicy(routed, null, workspace).mode());
    }

    @Test
    void filesystemRoutes_keepTheShellToolRegistered() throws Exception {
        Files.createDirectories(workspace);
        Path store = Files.createDirectories(workspace.resolve("stores"));

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystemWithShell(workspace))
                        .filesystemRoute("memory-stores", new LocalFilesystem(store))
                        .build();

        assertTrue(
                toolNames(agent).contains(ShellExecuteTool.NAME),
                "a routed workspace over a shell-capable primary must keep its shell tool,"
                        + " otherwise every skill silently loses code execution");
    }

    @Test
    void filesystemRoutes_keepTheShellToolRegisteredForSandboxPrimary() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("stores"));

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new SandboxBackedFilesystem())
                        .filesystemRoute("memory-stores", new LocalFilesystem(store))
                        .build();

        assertTrue(toolNames(agent).contains(ShellExecuteTool.NAME));
    }

    @Test
    void filesystemRoutes_keepTheLocalShellSkillPolicy() throws Exception {
        Files.createDirectories(workspace);
        Path store = Files.createDirectories(workspace.resolve("stores"));
        AbstractFilesystem routed =
                HarnessAgent.withFilesystemRoutes(
                        new LocalFilesystemWithShell(workspace),
                        Map.of("memory-stores", new LocalFilesystem(store)));

        assertEquals(
                ShellPathPolicy.Mode.LOCAL_WITH_SHELL,
                HarnessAgent.skillShellPolicy(routed, null, workspace).mode());
    }

    @Test
    void skillShellPolicy_looksThroughRoutingWrappers() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("stores"));
        Map<String, AbstractFilesystem> routes =
                Map.of("memory-stores", new LocalFilesystem(store));

        assertEquals(
                ShellPathPolicy.Mode.SANDBOX,
                HarnessAgent.skillShellPolicy(
                                new CompositeFilesystem(new SandboxBackedFilesystem(), routes),
                                null,
                                workspace)
                        .mode());
        assertEquals(
                ShellPathPolicy.Mode.SANDBOX,
                HarnessAgent.skillShellPolicy(
                                new RoutedSandboxFilesystem(new SandboxBackedFilesystem(), routes),
                                null,
                                workspace)
                        .mode());
        assertEquals(
                ShellPathPolicy.Mode.LOCAL_WITH_SHELL,
                HarnessAgent.skillShellPolicy(
                                new CompositeFilesystem(
                                        new LocalFilesystemWithShell(workspace), routes),
                                null,
                                workspace)
                        .mode());
        assertEquals(
                ShellPathPolicy.Mode.NO_SHELL,
                HarnessAgent.skillShellPolicy(
                                new CompositeFilesystem(new LocalFilesystem(workspace), routes),
                                null,
                                workspace)
                        .mode());
    }

    @Test
    void skillShellPolicy_matchesUnwrappedFilesystems() throws Exception {
        Files.createDirectories(workspace);

        // Wrappers add transparency only; they must not change the decision.
        assertEquals(
                ShellPathPolicy.Mode.LOCAL_WITH_SHELL,
                HarnessAgent.skillShellPolicy(
                                new LocalFilesystemWithShell(workspace), null, workspace)
                        .mode());
        assertEquals(
                ShellPathPolicy.Mode.SANDBOX,
                HarnessAgent.skillShellPolicy(new SandboxBackedFilesystem(), null, workspace)
                        .mode());
        assertEquals(
                ShellPathPolicy.Mode.NO_SHELL,
                HarnessAgent.skillShellPolicy(new LocalFilesystem(workspace), null, workspace)
                        .mode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"general-purpose", "isolated", "custom"})
    void localDelegationExecutesWithTheConfiguredShell(String childName) throws Exception {
        boolean windows = File.separatorChar == '\\';
        String binaryName = windows ? "pwsh.exe" : "pwsh";
        Path pwsh = findPwsh();

        Path bin = pwsh.toAbsolutePath().getParent();
        String shellName = binaryName;
        if (!windows) {
            bin = Files.createDirectory(workspace.resolve("bin"));
            shellName = "pwsh-agentscope-test";
            Files.createSymbolicLink(bin.resolve(shellName), pwsh.toRealPath());
        }
        var parentBuilder =
                HarnessAgent.builder()
                        .name("parent")
                        .model(stubModel())
                        .workspace(workspace)
                        .filesystem(
                                new LocalFilesystemSpec()
                                        .project(workspace)
                                        .shellPath(shellName)
                                        .inheritEnv(windows)
                                        .env("PATH", bin.toString())
                                        .env("AGENTSCOPE_DELEGATION_LOCAL_VAR", "parent"))
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("isolated")
                                        .description("Isolated local child")
                                        .inlineAgentsBody("Run the delegated task.")
                                        .build())
                        .subagentFactory(
                                "custom",
                                "Child with an explicit shell",
                                name ->
                                        HarnessAgent.builder()
                                                .name(name)
                                                .model(stubModel())
                                                .workspace(workspace.resolve("custom"))
                                                .filesystem(
                                                        new LocalFilesystemSpec()
                                                                .project(workspace)
                                                                .shellPath(
                                                                        windows
                                                                                ? System.getenv(
                                                                                        "ComSpec")
                                                                                : "/bin/sh"))
                                                .build());
        HarnessAgent parent = parentBuilder.build();
        HarnessAgent child =
                (HarnessAgent)
                        parentBuilder.buildSubagentEntries(workspace).stream()
                                .filter(entry -> entry.name().equals(childName))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(RuntimeContext.empty());

        String command =
                "Write-Output ('shell:' + (6*7) + ':'" + " + $env:AGENTSCOPE_DELEGATION_LOCAL_VAR)";
        assertShellOutput(parent, command, "shell:42:parent");
        if (childName.equals("custom")) {
            String childCommand =
                    windows
                            ? "if 1==1 echo explicit-child"
                            : "case x in x) echo explicit-child;; esac";
            assertShellOutput(child, childCommand, "explicit-child");
        } else {
            assertShellOutput(child, command, "shell:42:");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateIsolatedDeclarationUsesTheBuiltParentsShellAfterBuilderReuse(boolean dynamic)
            throws Exception {
        Path pwsh = findPwsh();
        boolean windows = File.separatorChar == '\\';
        if (!windows) {
            pwsh = Files.createSymbolicLink(workspace.resolve("pwsh test "), pwsh.toRealPath());
        }
        var builder =
                HarnessAgent.builder()
                        .name("first")
                        .model(stubModel())
                        .workspace(workspace)
                        .filesystem(
                                new LocalFilesystemSpec()
                                        .project(workspace)
                                        .projectWritable(!dynamic)
                                        .shellPath('"' + pwsh.toString() + '"'))
                        .filesystemRoute("notes", new LocalFilesystem(workspace.resolve("notes")));
        if (!dynamic) {
            builder.disableDynamicSubagents();
        }
        try (HarnessAgent first = builder.build();
                HarnessAgent second =
                        builder.name("second")
                                .workspace(Files.createDirectory(workspace.resolve("second")))
                                .filesystem(new LocalFilesystemSpec().project(workspace))
                                .build()) {
            String powerShellCommand = "Write-Output ('pwsh:' + (6 * 7))";
            assertShellOutput(first, powerShellCommand, "pwsh:42");
            assertShellOutput(
                    second,
                    windows ? "if 1==1 echo default" : "case x in x) echo default;; esac",
                    "default");

            var context =
                    RuntimeContext.builder().userId("alice").sessionId("late-declarations").build();
            assertFalse(first.getSubagentAgentManager().hasAgent("late-worker"));
            Path subagents = Files.createDirectories(workspace.resolve("alice/subagents"));
            Files.writeString(
                    subagents.resolve("late-worker.md"),
                    """
                    ---
                    description: Discovered after parent build
                    workspace:
                      mode: isolated
                    ---
                    Run the delegated task.
                    """);

            DefaultAgentManager manager;
            if (dynamic) {
                manager = first.getSubagentAgentManager(context);
            } else {
                var middleware =
                        first.getDelegate().getMiddlewares().stream()
                                .filter(SubagentsMiddleware.class::isInstance)
                                .map(SubagentsMiddleware.class::cast)
                                .findFirst()
                                .orElseThrow();
                middleware.onAgent(first, context, null, input -> Flux.empty()).blockLast();
                manager = context.get(AgentSpawnTool.CTX_AGENT_MANAGER, DefaultAgentManager.class);
            }
            try (HarnessAgent child =
                    assertInstanceOf(
                            HarnessAgent.class, manager.createAgent("late-worker", context))) {
                assertShellOutput(child, powerShellCommand, "pwsh:42");
            }
        }
    }

    private static Path findPwsh() {
        String binaryName = File.separatorChar == '\\' ? "pwsh.exe" : "pwsh";
        String path = System.getenv("PATH");
        Path pwsh =
                path == null
                        ? null
                        : Stream.of(path.split(Pattern.quote(File.pathSeparator)))
                                .filter(entry -> !entry.isEmpty())
                                .map(entry -> Path.of(entry).resolve(binaryName))
                                .filter(Files::isExecutable)
                                .findFirst()
                                .orElse(null);
        assumeTrue(pwsh != null, "pwsh must be on PATH");
        return pwsh.toAbsolutePath();
    }

    private static void assertShellOutput(HarnessAgent agent, String command, String expected) {
        var filesystem =
                assertInstanceOf(
                        AbstractSandboxFilesystem.class,
                        FilesystemUtils.primaryBackend(
                                agent.getWorkspaceManager().getFilesystem()));
        var response = filesystem.execute(RuntimeContext.empty(), command, 15);
        assertEquals(0, response.exitCode(), response.output());
        assertEquals(expected, response.output().strip());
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
}
