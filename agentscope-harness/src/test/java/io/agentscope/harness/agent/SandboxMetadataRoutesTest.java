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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SandboxMetadataRoutesTest {
    @TempDir Path workspace;

    @Test
    void localMetadataRoutesAreNamespacedByCaller() {
        Map<String, AbstractFilesystem> routes =
                SandboxMetadataRoutes.create(workspace, "agent-a", IsolationScope.USER, null, null);

        write(routes.get("MEMORY.md"), user("alice"), "/MEMORY.md", "alice memory");
        write(routes.get("MEMORY.md"), user("bob"), "/MEMORY.md", "bob memory");
        write(routes.get("memory/"), user("alice"), "/note.md", "alice note");

        assertEquals("alice memory", read(routes.get("MEMORY.md"), user("alice"), "/MEMORY.md"));
        assertEquals("bob memory", read(routes.get("MEMORY.md"), user("bob"), "/MEMORY.md"));
        assertEquals("alice note", read(routes.get("memory/"), user("alice"), "/note.md"));
        assertFalse(
                Files.exists(workspace.resolve("MEMORY.md")),
                "writes must not mutate the shared template root");
        assertTrue(
                Files.exists(workspace.resolve("agents/agent-a/users/alice/root/MEMORY.md")),
                "the local upper layer must be namespaced");
        assertTrue(
                Files.exists(workspace.resolve("agents/agent-a/users/alice/memory/note.md")),
                "directory routes must preserve their logical segment");
    }

    @Test
    void remoteMetadataRoutesAreNamespacedByCaller() {
        Map<String, AbstractFilesystem> routes =
                SandboxMetadataRoutes.create(
                        workspace, "agent-a", IsolationScope.USER, new InMemoryStore(), null);

        write(routes.get("MEMORY.md"), user("alice"), "/MEMORY.md", "alice memory");
        write(routes.get("MEMORY.md"), user("bob"), "/MEMORY.md", "bob memory");

        assertEquals("alice memory", read(routes.get("MEMORY.md"), user("alice"), "/MEMORY.md"));
        assertEquals("bob memory", read(routes.get("MEMORY.md"), user("bob"), "/MEMORY.md"));
        assertFalse(
                Files.exists(workspace.resolve("MEMORY.md")),
                "the local template remains read-only");
    }

    @Test
    void explicitRoutesAreCanonicalizedOverDefaults() {
        AbstractFilesystem explicit = new LocalFilesystem(workspace);
        Map<String, AbstractFilesystem> merged =
                SandboxMetadataRoutes.merge(
                        Map.of("memory/", new LocalFilesystem(workspace)),
                        Map.of("/memory", explicit));

        assertEquals(explicit, merged.get("memory/"));
        assertEquals(1, merged.keySet().stream().filter("memory/"::equals).count());
    }

    @Test
    void matchesUsesCanonicalWorkspaceRelativePrefixes() {
        Map<String, AbstractFilesystem> routes =
                SandboxMetadataRoutes.create(workspace, "agent-a", IsolationScope.USER, null, null);

        assertTrue(SandboxMetadataRoutes.matches("MEMORY.md", routes));
        assertTrue(SandboxMetadataRoutes.matches("memory/note.md", routes));
        assertTrue(SandboxMetadataRoutes.matches("agents/agent-a/tasks/task.json", routes));
        assertFalse(SandboxMetadataRoutes.matches("src/Main.java", routes));
    }

    private static RuntimeContext user(String id) {
        return RuntimeContext.builder().userId(id).sessionId(id + "-session").build();
    }

    private static void write(
            AbstractFilesystem filesystem, RuntimeContext rc, String path, String content) {
        assertTrue(filesystem.write(rc, path, content).isSuccess());
    }

    private static String read(AbstractFilesystem filesystem, RuntimeContext rc, String path) {
        var result = filesystem.read(rc, path, 0, 0);
        assertTrue(result.isSuccess());
        return result.fileData().content();
    }
}
