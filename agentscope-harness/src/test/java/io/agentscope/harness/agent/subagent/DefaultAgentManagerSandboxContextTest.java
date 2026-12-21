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
package io.agentscope.harness.agent.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.example.support.InMemorySandboxFilesystemSpec;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class DefaultAgentManagerSandboxContextTest {

    @TempDir Path workspace;

    @Test
    void childContextDropsSelfManagedSandboxDefaults() throws Exception {
        Path parentWorkspace = Files.createDirectories(workspace.resolve("parent"));
        SandboxContext parentSandbox =
                SandboxContext.builder().isolationScope(IsolationScope.USER).build();
        RuntimeContext parent =
                RuntimeContext.builder()
                        .sessionId("parent")
                        .userId("user")
                        .put(SandboxContext.class, parentSandbox)
                        .put(AbstractFilesystem.class, new LocalFilesystem(parentWorkspace))
                        .build();

        RuntimeContext child = DefaultAgentManager.childContext("child", "user", parent);

        assertNull(child.get(SandboxContext.class));
        assertNull(child.get(AbstractFilesystem.class));
    }

    @Test
    void childContextKeepsExplicitExternalSandbox() {
        Sandbox external = mock(Sandbox.class);
        SandboxContext externalContext = SandboxContext.builder().externalSandbox(external).build();
        RuntimeContext parent =
                RuntimeContext.builder()
                        .sessionId("parent")
                        .put(SandboxContext.class, externalContext)
                        .build();

        RuntimeContext child = DefaultAgentManager.childContext("child", null, parent);

        assertSame(externalContext, child.get(SandboxContext.class));
    }

    @Test
    void childContextKeepsExplicitExternalSandboxState() {
        SandboxState externalState = mock(SandboxState.class);
        SandboxContext externalContext =
                SandboxContext.builder().externalSandboxState(externalState).build();
        RuntimeContext parent =
                RuntimeContext.builder()
                        .sessionId("parent")
                        .put(SandboxContext.class, externalContext)
                        .build();

        RuntimeContext child = DefaultAgentManager.childContext("child", null, parent);

        assertSame(externalContext, child.get(SandboxContext.class));
    }

    @Test
    void childInvocationInstallsItsOwnSandboxDefaults() throws Exception {
        Path childWorkspace = Files.createDirectories(workspace.resolve("child"));
        AtomicReference<RuntimeContext> seen = new AtomicReference<>();
        InMemorySandboxFilesystemSpec childSpec = new InMemorySandboxFilesystemSpec();
        WorkspaceSpec parentWorkspaceSpec = new WorkspaceSpec();
        parentWorkspaceSpec.setRoot("/parent");
        SandboxContext parentSandbox =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.USER)
                        .workspaceSpec(parentWorkspaceSpec)
                        .build();

        try (HarnessAgent child =
                HarnessAgent.builder()
                        .name("child")
                        .model(stubModel("done"))
                        .workspace(childWorkspace)
                        .filesystem(childSpec)
                        .journalEnabled(false)
                        .middleware(captureContext(seen))
                        .build()) {
            DefaultAgentManager manager =
                    new DefaultAgentManager(
                            List.of(new SubagentEntry("child", "child", ignored -> child, null)),
                            null);

            RuntimeContext parent =
                    RuntimeContext.builder()
                            .sessionId("parent")
                            .userId("user")
                            .put(SandboxContext.class, parentSandbox)
                            .put(
                                    AbstractFilesystem.class,
                                    new LocalFilesystem(workspace.resolve("parent")))
                            .build();

            manager.invokeAgent(child, "child-session", "user", "work", parent).block();
        }

        RuntimeContext effective = seen.get();
        assertNotNull(effective);
        SandboxContext sandboxContext = effective.get(SandboxContext.class);
        assertNotNull(sandboxContext);
        assertNotSame(parentSandbox, sandboxContext);

        WorkspaceProjectionEntry projection =
                (WorkspaceProjectionEntry)
                        sandboxContext
                                .getWorkspaceSpec()
                                .getEntries()
                                .get(SandboxFilesystemSpec.WORKSPACE_PROJECTION_ENTRY_KEY);
        assertNotNull(projection);
        assertEquals(
                childWorkspace.toAbsolutePath().normalize().toString(), projection.getSourceRoot());
        assertInstanceOf(SandboxBackedFilesystem.class, effective.get(AbstractFilesystem.class));
    }

    private static MiddlewareBase captureContext(AtomicReference<RuntimeContext> seen) {
        return new MiddlewareBase() {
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
        };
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
}
