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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Verifies the two backend profiles derived from the configured primary filesystem. */
class AgentFilesystemProfileTest {

    @TempDir Path workspace;

    @Test
    void autoWithoutShellKeepsTheVirtualRouteAsTheAgentFilesystem() {
        LocalFilesystem primary = new LocalFilesystem(workspace);
        LocalFilesystem metadata = new LocalFilesystem(workspace.resolve("meta"));
        CompositeFilesystem platform =
                new CompositeFilesystem(primary, Map.of("memory/", metadata));

        AgentFilesystemProfile.Layout layout = AgentFilesystemProfile.AUTO.resolve(platform);

        assertSame(platform, layout.workspaceFs());
        assertSame(platform, layout.platformFs());
        assertFalse(layout.shellWorkspace());
        assertFalse(layout.shellEnabled());
    }

    @Test
    void autoWithSandboxShellSplitsAgentAndMetadataFilesystems() {
        SandboxBackedFilesystem primary = new SandboxBackedFilesystem();
        LocalFilesystem metadata = new LocalFilesystem(workspace.resolve("meta"));
        RoutedSandboxFilesystem platform =
                new RoutedSandboxFilesystem(primary, Map.of("memory/", metadata));

        AgentFilesystemProfile.Layout layout = AgentFilesystemProfile.AUTO.resolve(platform);

        assertSame(primary, layout.workspaceFs(), "file tools must not see metadata routes");
        assertSame(platform, layout.platformFs(), "metadata routes stay available internally");
        assertTrue(layout.shellWorkspace());
        assertTrue(layout.shellEnabled());
    }

    @Test
    void sandboxWithoutRoutesStillUsesItselfAsBothFilesystems() {
        SandboxBackedFilesystem primary = new SandboxBackedFilesystem();

        AgentFilesystemProfile.Layout layout = AgentFilesystemProfile.AUTO.resolve(primary);

        assertSame(primary, layout.workspaceFs());
        assertSame(primary, layout.platformFs());
        assertTrue(layout.shellWorkspace());
    }

    @Test
    void localOverlayKeepsItsShellBackendAndSeparatesMetadataRoutes() {
        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);
        LocalFilesystem metadata = new LocalFilesystem(workspace.resolve("meta"));
        CompositeFilesystem platform =
                new CompositeFilesystem(primary, Map.of("memory/", metadata));

        AgentFilesystemProfile.Layout layout = AgentFilesystemProfile.AUTO.resolve(platform);

        assertSame(primary, layout.workspaceFs());
        assertSame(platform, layout.platformFs());
        assertTrue(layout.shellWorkspace());
    }

    @Test
    void explicitShellProfileRejectsANonShellBackend() {
        LocalFilesystem metadata = new LocalFilesystem(workspace.resolve("meta"));
        CompositeFilesystem platform =
                new CompositeFilesystem(
                        new LocalFilesystem(workspace), Map.of("memory/", metadata));

        assertThrows(
                IllegalArgumentException.class,
                () -> AgentFilesystemProfile.SHELL_WORKSPACE.resolve(platform));
    }

    @Test
    void explicitVirtualProfileDisablesShellEvenOnACapableBackend() {
        SandboxBackedFilesystem primary = new SandboxBackedFilesystem();
        LocalFilesystem metadata = new LocalFilesystem(workspace.resolve("meta"));
        CompositeFilesystem platform =
                new CompositeFilesystem(primary, Map.of("memory/", metadata));

        AgentFilesystemProfile.Layout layout =
                AgentFilesystemProfile.VIRTUAL_ROUTED.resolve(platform);

        assertSame(platform, layout.workspaceFs());
        assertFalse(layout.shellWorkspace());
        assertFalse(layout.shellEnabled());
    }
}
