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

import static io.agentscope.harness.agent.AgentFsProbeSupport.RT;
import static io.agentscope.harness.agent.AgentFsProbeSupport.build;
import static io.agentscope.harness.agent.AgentFsProbeSupport.text;
import static io.agentscope.harness.agent.AgentFsProbeSupport.tool;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.tool.FilesystemTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Probes the three list_files path shapes for a mode-1 style workspace. */
class ListFilesRootProbeTest {

    @TempDir Path workspace;
    @TempDir Path store;

    @Test
    void rootListsHostRootWorkspaceListsVirtualTreeAndRouteListsItsContent() throws Exception {
        Files.writeString(workspace.resolve("local.txt"), "in workspace");
        Files.writeString(store.resolve("note.md"), "in memory route");

        HarnessAgent agent =
                build(
                        workspace,
                        new LocalFilesystem(workspace),
                        Map.of("memory/", new LocalFilesystem(store, true, 10)));
        FilesystemTool tools = tool(agent);
        String workspacePath = workspace.toAbsolutePath().toString();

        String root = text(tools.listFiles(RT, "/"));
        assertFalse(root.isBlank(), "list_files(\"/\") must show the real root entries");
        assertFalse(root.contains("../../"), "entries must not be relativized: " + root);
        assertFalse(root.contains("[DIR]  /"), "entries must be bare names: " + root);
        assertFalse(root.contains("[FILE] /"), "entries must be bare names: " + root);

        String workspaceListing = text(tools.listFiles(RT, workspacePath));
        assertTrue(workspaceListing.contains("local.txt"), workspaceListing);
        assertTrue(workspaceListing.contains("memory"), workspaceListing);

        String routeListing = text(tools.listFiles(RT, workspacePath + "/memory"));
        assertTrue(routeListing.contains("note.md"), routeListing);
    }

    @Test
    void grepAndGlobUseLinuxPathShapes() throws Exception {
        Files.writeString(workspace.resolve("inside.txt"), "needle");
        Path parent = workspace.toAbsolutePath().getParent();
        Path outside = parent.resolve("outside-probe-" + System.nanoTime() + ".txt");
        Files.writeString(outside, "needle");
        try {
            HarnessAgent agent = build(workspace, new LocalFilesystem(workspace), Map.of());
            FilesystemTool tools = tool(agent);

            String insideGrep = text(tools.grepFiles(RT, "needle", ".", null));
            assertTrue(insideGrep.contains("inside.txt:1:"), insideGrep);
            assertFalse(
                    insideGrep.contains(workspace.toAbsolutePath().toString().replace('\\', '/')),
                    "a relative grep root must report relative paths: " + insideGrep);
            String workspaceRoot = workspace.toAbsolutePath().toString();
            assertTrue(
                    text(tools.grepFiles(RT, "needle", workspaceRoot, null))
                            .startsWith("inside.txt:1:"));
            assertTrue(text(tools.globFiles(RT, "*.txt", workspaceRoot)).startsWith("inside.txt"));

            String outsidePath = outside.toAbsolutePath().toString().replace('\\', '/');
            String outsideGrep = text(tools.grepFiles(RT, "needle", parent.toString(), "*.txt"));
            assertTrue(
                    outsideGrep.contains(outsidePath),
                    "an absolute grep root must report absolute paths: " + outsideGrep);

            String outsideGlob = text(tools.globFiles(RT, "*.txt", parent.toString()));
            assertTrue(
                    outsideGlob.contains(outsidePath),
                    "an absolute glob root must report absolute paths: " + outsideGlob);
        } finally {
            Files.deleteIfExists(outside);
        }
    }
}
