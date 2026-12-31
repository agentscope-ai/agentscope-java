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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for #5101: a filesystem backend that throws on read (e.g. a sandbox
 * filesystem used before its lease exists) must behave like an empty read so the host-side
 * fallback of the two-layer read still engages, instead of the exception escaping to callers
 * that then silently drop the file (tools.json) or hard-fail.
 */
class WorkspaceManagerTwoLayerReadTest {

    /** Filesystem whose every operation throws, like a sandbox backend outside a call. */
    private static AbstractFilesystem throwingFilesystem() {
        return (AbstractFilesystem)
                Proxy.newProxyInstance(
                        WorkspaceManagerTwoLayerReadTest.class.getClassLoader(),
                        new Class<?>[] {AbstractFilesystem.class},
                        (proxy, method, args) -> {
                            throw new IllegalStateException(
                                    "No active sandbox — sandbox filesystem used outside of a"
                                            + " call context");
                        });
    }

    @Test
    void managedFileReadFallsBackToHostCopyWhenFilesystemThrows(@TempDir Path workspace)
            throws Exception {
        Files.writeString(
                workspace.resolve("tools.json"), "{\"mcpServers\":{}}", StandardCharsets.UTF_8);

        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, throwingFilesystem(), null)) {
            assertEquals(
                    "{\"mcpServers\":{}}",
                    manager.readManagedWorkspaceFileUtf8(RuntimeContext.empty(), "tools.json"));
            assertEquals("", manager.readAgentsMd(RuntimeContext.empty()));
        }
    }

    @Test
    void namespacedRuntimeDataReadFallsBackWhenFilesystemThrows(@TempDir Path workspace)
            throws Exception {
        Files.writeString(workspace.resolve("MEMORY.md"), "host memory", StandardCharsets.UTF_8);

        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, throwingFilesystem(), null)) {
            assertEquals("host memory", manager.readMemoryMd(RuntimeContext.empty()));
        }
    }
}
