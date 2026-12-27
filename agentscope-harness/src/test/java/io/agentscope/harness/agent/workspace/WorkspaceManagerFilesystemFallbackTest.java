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
package io.agentscope.harness.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceManagerFilesystemFallbackTest {

    @Test
    void readFallsBackToHostCopyWhenFilesystemThrows(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "host copy", StandardCharsets.UTF_8);
        AbstractFilesystem filesystem = mock(AbstractFilesystem.class);
        when(filesystem.read(any(RuntimeContext.class), anyString(), anyInt(), anyInt()))
                .thenThrow(new IllegalStateException("No active sandbox"));

        try (WorkspaceManager manager = new WorkspaceManager(workspace, filesystem)) {
            assertEquals("host copy", manager.readAgentsMd(RuntimeContext.empty()));
        }
    }

    @Test
    void namespacedReadFallsBackToCallerCopyWhenFilesystemThrows(@TempDir Path workspace)
            throws Exception {
        Files.writeString(workspace.resolve("MEMORY.md"), "root copy", StandardCharsets.UTF_8);
        Path namespaced = workspace.resolve("alice").resolve("MEMORY.md");
        Files.createDirectories(namespaced.getParent());
        Files.writeString(namespaced, "namespaced copy", StandardCharsets.UTF_8);

        AbstractFilesystem filesystem = mock(AbstractFilesystem.class);
        when(filesystem.read(any(RuntimeContext.class), anyString(), anyInt(), anyInt()))
                .thenThrow(new IllegalStateException("No active sandbox"));
        NamespaceFactory namespace = rc -> List.of(rc.getUserId());
        RuntimeContext alice = RuntimeContext.builder().userId("alice").sessionId("s-1").build();

        try (WorkspaceManager manager =
                WorkspaceManager.withNamespace(workspace, filesystem, namespace)) {
            assertEquals(
                    "namespaced copy",
                    manager.readMemoryMd(alice),
                    "filesystem throw should fall back to the caller's namespaced copy");

            Files.delete(namespaced);
            assertEquals(
                    "",
                    manager.readMemoryMd(alice),
                    "a missing namespaced copy must not fall back to the workspace-root copy");
        }
    }
}
