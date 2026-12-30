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
package io.agentscope.harness.agent.filesystem.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Marketplace-staged skills live under `.skills-cache/<scope>/...`, where the stager's scope
 * segment is already the namespace an isolation-scoped filesystem would apply. Re-prefixing
 * such paths doubles the namespace and makes staged skill files unreachable through the file
 * tools (#3426).
 */
class LocalFilesystemSkillsCacheNamespaceTest {

    @TempDir Path workspace;

    private static final String SESSION = "sess-1791248963782-yn3ubi";
    private static final String SKILL_BODY = "---\nname: sales-order-manager\n---\nbody";

    @Test
    void stagedSkillsCachePathsKeepTheirScopeInsteadOfDoublePrefixing() throws Exception {
        NamespaceFactory namespace = rc -> List.of(SESSION);
        LocalFilesystem fs =
                new LocalFilesystem(workspace, LocalFsMode.SANDBOXED, null, 64, namespace);
        RuntimeContext rc = RuntimeContext.builder().sessionId(SESSION).build();

        // The layout MarketplaceStager produces: .skills-cache/<scope>/<source-ns>/<skill>/.
        String staged = ".skills-cache/" + SESSION + "/database/sales-order-manager/SKILL.md";
        Files.createDirectories(workspace.resolve(staged).getParent());
        Files.writeString(workspace.resolve(staged), SKILL_BODY);
        // A plain workspace file that DOES need the namespace prefix.
        Files.createDirectories(workspace.resolve(SESSION).resolve("notes"));
        Files.writeString(workspace.resolve(SESSION).resolve("notes").resolve("todo.txt"), "plain");

        ReadResult stagedRead = fs.read(rc, staged, 0, 4096);
        assertNotNull(stagedRead);
        assertTrue(stagedRead.isSuccess(), "staged read error: " + stagedRead.error());
        assertEquals(
                SKILL_BODY,
                stagedRead.fileData().content(),
                "the staged skill file must resolve without a second namespace prefix");

        ReadResult plainRead = fs.read(rc, "notes/todo.txt", 0, 4096);
        assertNotNull(plainRead);
        assertTrue(plainRead.isSuccess(), "plain read error: " + plainRead.error());
        assertEquals(
                "plain",
                plainRead.fileData().content(),
                "ordinary workspace files keep their namespace prefix");

        var listing = fs.ls(rc, ".skills-cache/" + SESSION + "/database");
        assertNotNull(listing);
        assertTrue(
                String.valueOf(listing).contains("sales-order-manager"),
                "the staged skill directory must be listable");
    }
}
