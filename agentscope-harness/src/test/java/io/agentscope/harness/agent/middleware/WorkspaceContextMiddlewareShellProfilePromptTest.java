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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The shell profile must not advertise metadata as paths in the agent-facing path space. */
class WorkspaceContextMiddlewareShellProfilePromptTest {

    @TempDir Path workspace;
    private WorkspaceManager workspaceManager;

    @AfterEach
    void closeWorkspaceManager() {
        if (workspaceManager != null) {
            workspaceManager.close();
            workspaceManager = null;
        }
    }

    @Test
    void shellProfileUsesToolsAndContextInsteadOfMetadataPaths() {
        WorkspaceManager wm = workspaceManagerWithInjectedRules("persona marker: keep this rule");
        WorkspaceContextMiddleware middleware = new WorkspaceContextMiddleware(wm);
        middleware.setShellWorkspace(true);

        RuntimeContext rc = RuntimeContext.empty();
        String prompt = WorkspacePromptTestSupport.render(middleware, rc, "BASE");

        // The memory item keeps the shared workspace:MEMORY.md source label; the shell guidance
        // must not direct the agent to metadata paths.
        String guidancePrompt = prompt.replace("source=\"workspace:MEMORY.md\"", "");
        for (String metadataPath : List.of("MEMORY.md", "memory/", "skills/", "plans/")) {
            assertFalse(
                    guidancePrompt.contains(metadataPath),
                    metadataPath + " in prompt: " + guidancePrompt);
        }
        assertFalse(prompt.contains("Shell commands use the primary backend"));
        assertTrue(prompt.contains("knowledge/KNOWLEDGE.md"), prompt);
        assertFalse(
                rc.get(WorkspaceContextMaterials.class).items().stream()
                        .anyMatch(
                                item ->
                                        item.kind().equals("knowledge")
                                                && item.content()
                                                        .contains("custom knowledge summary")));
        assertTrue(prompt.contains("persona marker: keep this rule"), prompt);
        assertTrue(prompt.contains("memory_search"), prompt);
        assertTrue(prompt.contains("memory_save"), prompt);
        assertTrue(
                prompt.contains("File tools and shell share the same workspace filesystem"),
                prompt);
        assertTrue(
                prompt.contains("Internal harness state is exposed through dedicated tools"),
                prompt);
    }

    @Test
    void virtualProfileStillDescribesMetadataAsWorkspacePaths() {
        WorkspaceManager wm = workspaceManagerWithInjectedRules("persona marker: keep this rule");
        WorkspaceContextMiddleware middleware = new WorkspaceContextMiddleware(wm);

        RuntimeContext rc = RuntimeContext.empty();
        String prompt = WorkspacePromptTestSupport.render(middleware, rc, "BASE");

        assertTrue(prompt.contains("MEMORY.md"), prompt);
        assertTrue(prompt.contains("memory/"), prompt);
        assertTrue(prompt.contains("Apply the AGENTS.md persona"), prompt);
        assertTrue(
                rc.get(WorkspaceContextMaterials.class).items().stream()
                        .anyMatch(
                                item ->
                                        item.kind().equals("knowledge")
                                                && item.content()
                                                        .contains("custom knowledge summary")));
        assertFalse(prompt.contains("File tools and shell share the same workspace filesystem"));
    }

    private WorkspaceManager workspaceManagerWithInjectedRules(String agentsContent) {
        AbstractSandboxFilesystem fs = mock(AbstractSandboxFilesystem.class);
        when(fs.readSnapshot(any())).thenCallRealMethod();
        when(fs.id()).thenReturn("sandbox-test");
        when(fs.read(any(), anyString(), anyInt(), anyInt()))
                .thenReturn(ReadResult.success(new FileData("", "utf-8")));
        when(fs.glob(any(), anyString(), anyString())).thenReturn(GlobResult.success(List.of()));
        workspaceManager =
                new WorkspaceManager(workspace, fs) {
                    @Override
                    public String readAgentsMd(RuntimeContext rc) {
                        return agentsContent;
                    }

                    @Override
                    public String readKnowledgeMd(RuntimeContext rc) {
                        return "custom knowledge summary";
                    }
                };
        return workspaceManager;
    }
}
