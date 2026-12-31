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
package io.agentscope.harness.agent.tool;

import static io.agentscope.core.message.ToolResultState.ERROR;
import static io.agentscope.core.message.ToolResultState.SUCCESS;
import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.middleware.HarnessSkillMiddleware;
import io.agentscope.harness.agent.skill.runtime.HarnessSkillEntry;
import io.agentscope.harness.agent.skill.runtime.SkillCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ScopedSkillFilesTest {

    @ParameterizedTest
    @CsvSource({"USER,false", "SESSION,false", "USER,true", "SESSION,true"})
    void fileToolsSeeOnlyTheCallersGrantedSkillFiles(
            IsolationScope scope, boolean sameRoot, @TempDir Path tmp) throws Exception {
        Path workspace = Files.createDirectory(tmp.resolve("workspace"));
        Path project = sameRoot ? workspace : Files.createDirectory(tmp.resolve("project"));
        Path docx = Files.createDirectories(tmp.resolve("market/docx"));
        Files.writeString(
                docx.resolve("SKILL.md"),
                "---\nname: docx\ndescription: Demo\n---\nSee docx-js.md");
        Files.writeString(docx.resolve("docx-js.md"), "guide");
        Files.createDirectory(docx.resolve("references"));
        Files.writeString(docx.resolve("references/example.md"), "nested");
        var repo = new FileSystemSkillRepository(docx.getParent(), false, "market");
        var local = new LocalFilesystemSpec().project(project).isolationScope(scope);
        try (var agent =
                HarnessAgent.builder()
                        .name("skills")
                        .model(mock(Model.class))
                        .workspace(workspace)
                        .filesystem(local)
                        .skillRepository(repo)
                        .build()) {
            var skills =
                    agent.getDelegate().getMiddlewares().stream()
                            .filter(HarnessSkillMiddleware.class::isInstance)
                            .map(HarnessSkillMiddleware.class::cast)
                            .findFirst()
                            .orElseThrow();
            var owner =
                    RuntimeContext.builder().userId("alice@example.org").sessionId("s1").build();
            var other =
                    RuntimeContext.builder()
                            .userId(scope == IsolationScope.USER ? "bob" : "alice@example.org")
                            .sessionId(scope == IsolationScope.SESSION ? "s2" : "s1")
                            .build();
            skills.onSystemPrompt(agent.getDelegate(), owner, "").block();
            skills.onSystemPrompt(agent.getDelegate(), other, "").block();
            var entry = skills.runtime().currentCatalog(owner).get("docx_market");
            Path root = Path.of(entry.filesRoot());
            Path file = root.resolve("docx-js.md");
            String relative = workspace.relativize(file).toString().replace('\\', '/');

            String listing = assertText(call(agent, owner, "list_files", root.toString()), SUCCESS);
            assertTrue(listing.contains("[FILE] " + relative + " ("), listing);
            for (String path : List.of(file.toString(), relative)) {
                assertEquals("guide", assertText(call(agent, owner, "read_file", path), SUCCESS));
                assertEquals(ERROR, call(agent, other, "read_file", path).getState());
            }

            assertTrue(listing.contains("references/"), listing);
            var fs = agent.getWorkspaceManager().getFilesystem();
            String nested = workspace.relativize(root.resolve("references/example.md")).toString();
            assertEquals("nested", assertText(call(agent, owner, "read_file", nested), SUCCESS));
            String dir = workspace.relativize(root).toString().replace('\\', '/');
            assertTrue(
                    fs.glob(owner, "*.md", dir).matches().stream()
                            .anyMatch(f -> relative.equals(f.path())));
            assertTrue(
                    fs.grep(owner, "guide", dir, null).matches().stream()
                            .anyMatch(m -> relative.equals(m.path())));
            assertFalse(fs.exists(other, relative));
            assertThrows(SecurityException.class, () -> fs.write(owner, relative, "overwrite"));
            assertEquals("guide", Files.readString(file));
            var inherited =
                    RuntimeContext.builder().from(owner).userId("bob").sessionId("s2").build();
            assertEquals(ERROR, call(agent, inherited, "read_file", relative).getState());
            var restricted =
                    RuntimeContext.builder()
                            .from(owner)
                            .put(
                                    CapabilitySurface.class,
                                    new CapabilitySurface(Set.of(), null, null))
                            .build();
            assertEquals(ERROR, call(agent, restricted, "read_file", relative).getState());

            // The staged file outlives the grant that made it visible.
            owner.put(SkillFilter.class, SkillFilter.none());
            skills.onSystemPrompt(agent.getDelegate(), owner, "").block();
            assertTrue(Files.exists(file));
            assertEquals(ERROR, call(agent, owner, "read_file", relative).getState());
        }
    }

    @Test
    void skillLinksCannotExposeFilesOutsideTheGrant(@TempDir Path workspace) throws IOException {
        Path root = Files.createDirectories(workspace.resolve(".skills-cache/alice/market/docx"));
        Path outside = Files.writeString(workspace.resolve("outside.txt"), "private");
        try {
            Files.createSymbolicLink(root.resolve("link.txt"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "Symbolic links unavailable: " + e.getMessage());
        }
        var skill = new AgentSkill("docx", "Demo", "Body", Map.of(), "market");
        var catalog = SkillCatalog.of(List.of(new HarnessSkillEntry(skill, null, root.toString())));
        var rc = RuntimeContext.builder().userId("alice").put(SkillCatalog.class, catalog).build();
        var fs =
                new LocalFilesystemSpec()
                        .project(workspace)
                        .toFilesystem(workspace, IsolationScope.USER.toNamespaceFactory());
        String dir = workspace.relativize(root).toString();
        assertFalse(fs.read(rc, dir + "/link.txt", 0, 0).isSuccess());
        assertTrue(fs.ls(rc, dir).entries().isEmpty());
        assertThrows(
                IllegalArgumentException.class, () -> fs.read(rc, dir + "/../docx/link.txt", 0, 0));
    }

    private static ToolResultBlock call(
            HarnessAgent agent, RuntimeContext ctx, String tool, String path) {
        var param = ToolCallParam.builder().runtimeContext(ctx).input(Map.of("path", path)).build();
        return agent.getToolkit().getTool(tool).callAsync(param).block(Duration.ofSeconds(5));
    }
}
