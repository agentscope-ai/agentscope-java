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
package io.agentscope.harness.agent.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceSkillRepositoryTest {

    @TempDir Path workspace;

    private LocalFilesystem fs;

    @BeforeEach
    void setUp() {
        fs = new LocalFilesystem(workspace);
    }

    @Test
    void explicitWritesAndDefaultOperationsStayInTheirOwnNamespaces() {
        LocalFilesystem namespaced =
                new LocalFilesystem(
                        workspace,
                        false,
                        64,
                        ctx -> ctx.getUserId() == null ? List.of() : List.of(ctx.getUserId()));
        WorkspaceSkillRepository repo = new WorkspaceSkillRepository(namespaced, "skills", "test");
        RuntimeContext alice = RuntimeContext.builder().userId("alice").build();
        RuntimeContext bob = RuntimeContext.builder().userId("bob").build();
        AgentSkill skill =
                AgentSkill.builder()
                        .name("shared-name")
                        .description("A test skill")
                        .skillContent("# Body")
                        .build();
        assertTrue(repo.save(List.of(skill), false, alice));
        assertTrue(repo.save(List.of(skill), false, bob));
        assertTrue(repo.save(List.of(skill), false));
        assertFalse(repo.save(List.of(skill), false, alice));
        assertTrue(repo.writeSkillFile("shared-name", "notes.txt", "alice", alice));
        assertTrue(repo.writeSkillFile("shared-name", "notes.txt", "bob", bob));
        assertEquals("alice", repo.readSkillFile("shared-name", "notes.txt", alice));
        assertEquals("bob", repo.readSkillFile("shared-name", "notes.txt", bob));
        assertNull(repo.readSkillFile("shared-name", "notes.txt"));
        assertTrue(repo.deleteSkillFile("shared-name", "notes.txt", alice));
        assertEquals("bob", repo.readSkillFile("shared-name", "notes.txt", bob));
        assertTrue(repo.delete("shared-name", alice));
        assertFalse(repo.skillExists("shared-name", alice));
        assertTrue(repo.skillExists("shared-name", bob));
        assertTrue(repo.skillExists("shared-name"));
    }

    // =========================================================================
    //  Read path
    // =========================================================================

    @Nested
    class ReadPath {

        @Test
        void getAllSkillsLoadsOnlySkillMd() throws IOException {
            writeSkill("alpha", "First skill description here.", "# Alpha\nBody.\n");
            writeSkill("beta", "Second skill description here.", "# Beta\nBody.\n");
            // A resource file that is NOT SKILL.md — must not surface as a skill.
            writeResource("skills/alpha/references/guide.md", "guide content");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            List<AgentSkill> skills = repo.getAllSkills();
            assertEquals(2, skills.size());

            List<String> names = repo.getAllSkillNames();
            assertTrue(names.contains("alpha"));
            assertTrue(names.contains("beta"));
        }

        @Test
        void getSkillFindsByName() throws IOException {
            writeSkill("csv-sum", "Sum CSV columns.", "# CSV Sum\nBody.");
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            AgentSkill loaded = repo.getSkill("csv-sum");
            assertNotNull(loaded);
            assertEquals("csv-sum", loaded.getName());
            assertEquals("Sum CSV columns.", loaded.getDescription());
            assertTrue(loaded.getSkillContent().contains("# CSV Sum"));
        }

        @Test
        void resourcesIsAlwaysEmptyOnAgentSkill() throws IOException {
            writeSkill("alpha", "Alpha description here.", "# Alpha");
            writeResource("skills/alpha/references/guide.md", "guide content");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            AgentSkill loaded = repo.getSkill("alpha");
            // Lazy semantics: AgentSkill.resources stays empty; runtime walks resourcesFor()
            // instead. Verifies we are not accidentally preloading.
            assertTrue(loaded.getResources().isEmpty());
            assertFalse(loaded.isResourcesLoaded());
        }

        @Test
        void metadataDirectoriesAreSkipped() throws IOException {
            writeSkill("real-skill", "Real skill.", "# Real");
            // Skill living under _drafts/ should NOT be enumerated.
            writeSkillAt("skills/_drafts/draft-skill", "Draft skill desc.", "# Draft");
            // Skill living under .archive/ should NOT be enumerated.
            writeSkillAt("skills/.archive/old-skill", "Old skill desc.", "# Old");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            List<String> names = repo.getAllSkillNames();
            assertEquals(1, names.size());
            assertEquals("real-skill", names.get(0));
        }

        @Test
        void sourceDefaultsToWorkspace() {
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            assertEquals("workspace", repo.getSource());
        }

        @Test
        void sourceOverrideRespected() {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "custom-src", false);
            assertEquals("custom-src", repo.getSource());
        }

        @Test
        void emptyDirectoryReturnsEmptyList() {
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            assertTrue(repo.getAllSkills().isEmpty());
            assertTrue(repo.getAllSkillNames().isEmpty());
            assertFalse(repo.skillExists("anything"));
            assertNull(repo.getSkill("anything"));
        }
    }

    @Nested
    class NestedSkills {

        @Test
        void nestedSkillResourcesAndSubFilesUseTheManifestParentDirectory() throws IOException {
            Path skillDir = workspace.resolve("skills/category/team/deep-dir");
            Files.createDirectories(skillDir);
            Files.writeString(
                    skillDir.resolve("SKILL.md"),
                    skillMd("nested-skill", "Nested description.", "# Nested"));
            writeResource("skills/category/team/deep-dir/references/guide.md", "nested guide");

            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);

            assertEquals(List.of("nested-skill"), repo.getAllSkillNames());
            assertEquals("nested-skill", repo.getSkill("nested-skill").getName());
            assertEquals("skills/category/team/deep-dir", repo.resolveSkillRoot("nested-skill"));

            SkillResources resources = repo.resourcesFor("nested-skill", RuntimeContext.empty());
            assertEquals(Optional.of("nested guide"), resources.read("references/guide.md"));
            assertTrue(resources.list().contains("references/guide.md"));
            assertEquals("nested guide", repo.readSkillFile("nested-skill", "references/guide.md"));

            assertTrue(repo.writeSkillFile("nested-skill", "scripts/run.sh", "echo hi"));
            assertEquals("echo hi", repo.readSkillFile("nested-skill", "scripts/run.sh"));
            assertTrue(repo.deleteSkillFile("nested-skill", "scripts/run.sh"));
            assertNull(repo.readSkillFile("nested-skill", "scripts/run.sh"));
        }

        @Test
        void nestedSkillSaveAndDeleteKeepUsingTheExistingDirectory() throws IOException {
            Path skillDir = workspace.resolve("skills/category/team/nested-dir");
            Files.createDirectories(skillDir);
            Files.writeString(
                    skillDir.resolve("SKILL.md"),
                    skillMd("nested-skill", "Nested description.", "# Nested"));
            Path flatDuplicate = workspace.resolve("skills/nested-skill");

            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);

            AgentSkill current = repo.getSkill("nested-skill");
            assertNotNull(current);
            AgentSkill updated = current.toBuilder().skillContent("# Updated").build();

            assertTrue(repo.save(List.of(updated), true));
            assertTrue(Files.isDirectory(skillDir));
            assertFalse(Files.exists(flatDuplicate));
            assertTrue(repo.getSkill("nested-skill").getSkillContent().contains("# Updated"));
            assertFalse(repo.save(List.of(updated), false));

            assertTrue(repo.delete("nested-skill"));
            assertFalse(Files.exists(skillDir));
            assertFalse(repo.skillExists("nested-skill"));
        }

        @Test
        void metadataDirectoriesAreSkippedAtNestedDepths() throws IOException {
            writeSkillAt("skills/category/_drafts/draft-skill", "Draft skill desc.", "# Draft");
            writeSkillAt("skills/category/.archive/old-skill", "Old skill desc.", "# Old");
            writeSkillAt("skills/category/.audit/audit-skill", "Audit skill desc.", "# Audit");
            writeSkillAt("skills/category/visible", "Visible skill desc.", "# Visible");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            assertEquals(List.of("visible"), repo.getAllSkillNames());
        }

        @Test
        void equivalentSkillRootSpellingsApplyMetadataAndDepthFiltersConsistently()
                throws IOException {
            writeSkillAt("skills/direct", "Direct description here.", "# Direct");
            writeSkillAt("skills/tier/two", "Two description here.", "# Two");
            writeSkillAt("skills/.archive/hidden", "Hidden description here.", "# Hidden");

            for (String base : List.of("skills", "./skills", "skills/", "./skills//")) {
                WorkspaceSkillRepository depthOne =
                        new WorkspaceSkillRepository(fs, base, "test", false, 1);
                assertEquals(
                        List.of("direct"),
                        depthOne.getAllSkillNames(),
                        "maxScanDepth=1 base=" + base);

                WorkspaceSkillRepository depthTwo =
                        new WorkspaceSkillRepository(fs, base, "test", false, 2);
                assertEquals(
                        List.of("direct", "two"),
                        depthTwo.getAllSkillNames(),
                        "maxScanDepth=2 base=" + base);
            }
        }

        @Test
        void maxScanDepthLimitsNestedDiscoveryAndDefaultsToUnlimited() throws IOException {
            writeSkillAt("skills/direct", "Direct skill.", "# Direct");
            writeSkillAt("skills/a/two", "Depth two skill.", "# Two");
            writeSkillAt("skills/a/b/three", "Depth three skill.", "# Three");

            WorkspaceSkillRepository depthTwo =
                    new WorkspaceSkillRepository(fs, "skills", "test", false, 2);
            assertEquals(2, depthTwo.getMaxScanDepth());
            assertEquals(List.of("two", "direct"), depthTwo.getAllSkillNames());
            assertNotNull(depthTwo.getSkill("two"));
            assertNull(depthTwo.getSkill("three"));
            assertFalse(depthTwo.skillExists("three"));
            assertTrue(depthTwo.resourcesFor("three", RuntimeContext.empty()).list().isEmpty());

            assertEquals(
                    List.of("direct"),
                    new WorkspaceSkillRepository(fs, "skills", "test", false, 1)
                            .getAllSkillNames());
            assertEquals(
                    List.of("three", "two", "direct"),
                    new WorkspaceSkillRepository(fs, "skills").getAllSkillNames());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new WorkspaceSkillRepository(fs, "skills", "test", false, 0));
        }

        @Test
        void duplicateSkillNamesUseTheLastManifestForLookupResourcesAndMutations()
                throws IOException {
            Path first = workspace.resolve("skills/a/demo");
            Path last = workspace.resolve("skills/b/demo");
            writeSkillAt("skills/a/demo", "A description here.", "# A");
            writeSkillAt("skills/b/demo", "B description here.", "# B");
            writeResource("skills/a/demo/marker.txt", "from-a");
            writeResource("skills/b/demo/marker.txt", "from-b");

            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);
            RuntimeContext ctx = RuntimeContext.empty();

            assertEquals(
                    List.of("A description here.", "B description here."),
                    repo.getAllSkills(ctx).stream().map(AgentSkill::getDescription).toList());
            assertEquals("B description here.", repo.getSkill("demo", ctx).getDescription());
            assertEquals("B description here.", repo.getSkill("demo").getDescription());
            assertEquals("skills/b/demo", repo.resolveSkillRoot("demo", ctx));
            assertEquals(Optional.of("from-b"), repo.resourcesFor("demo", ctx).read("marker.txt"));

            assertTrue(repo.writeSkillFile("demo", "note.txt", "target-b", ctx));
            assertTrue(Files.exists(last.resolve("note.txt")));
            assertFalse(Files.exists(first.resolve("note.txt")));
            assertEquals(Optional.of("target-b"), repo.resourcesFor("demo", ctx).read("note.txt"));

            AgentSkill updated =
                    repo.getSkill("demo", ctx).toBuilder().skillContent("# Updated B").build();
            assertTrue(repo.save(List.of(updated), true, ctx));
            assertTrue(Files.readString(last.resolve("SKILL.md")).contains("# Updated B"));
            assertFalse(Files.readString(first.resolve("SKILL.md")).contains("# Updated B"));

            assertTrue(repo.delete("demo", ctx));
            assertFalse(Files.exists(last));
            assertTrue(Files.exists(first.resolve("SKILL.md")));
            assertEquals(Optional.of("from-a"), repo.resourcesFor("demo", ctx).read("marker.txt"));
            assertEquals("A description here.", repo.getSkill("demo", ctx).getDescription());
        }

        @Test
        void saveFalseWithStaleEmptyContextPreservesSkillCreatedByAnotherContext()
                throws IOException {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);
            RuntimeContext staleContext = RuntimeContext.empty();
            RuntimeContext writerContext = RuntimeContext.empty();

            assertTrue(repo.getAllSkills(staleContext).isEmpty());

            AgentSkill created =
                    new AgentSkill(
                            "demo",
                            "Created by another context.",
                            "# Created by B",
                            Map.of("notes.txt", "resource-b"));
            assertTrue(repo.save(List.of(created), false, writerContext));
            String createdManifest = Files.readString(workspace.resolve("skills/demo/SKILL.md"));

            AgentSkill staleWrite =
                    new AgentSkill(
                            "demo",
                            "Stale context overwrite.",
                            "# Stale overwrite",
                            Map.of("notes.txt", "resource-a"));
            assertFalse(repo.save(List.of(staleWrite), false, staleContext));

            assertEquals(
                    createdManifest, Files.readString(workspace.resolve("skills/demo/SKILL.md")));
            assertEquals(
                    "resource-b", Files.readString(workspace.resolve("skills/demo/notes.txt")));
            assertEquals(
                    "Created by another context.",
                    repo.getSkill("demo", staleContext).getDescription());
        }

        @Test
        void staleContextsResolveFreshRootsForAllReadAndMutationOperations() throws IOException {
            Path first = workspace.resolve("skills/a/demo");
            writeSkillAt("skills/a/demo", "A description here.", "# A");
            writeResource("skills/a/demo/marker.txt", "from-a");
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);

            RuntimeContext readContext = RuntimeContext.empty();
            RuntimeContext writeContext = RuntimeContext.empty();
            RuntimeContext deleteFileContext = RuntimeContext.empty();
            RuntimeContext deleteContext = RuntimeContext.empty();
            RuntimeContext saveContext = RuntimeContext.empty();
            for (RuntimeContext ctx :
                    List.of(
                            readContext,
                            writeContext,
                            deleteFileContext,
                            deleteContext,
                            saveContext)) {
                assertEquals("A description here.", repo.getSkill("demo", ctx).getDescription());
            }

            Path last = workspace.resolve("skills/b/demo");
            writeSkillAt("skills/b/demo", "B description here.", "# B");
            writeResource("skills/b/demo/marker.txt", "from-b");

            assertEquals("skills/b/demo", repo.resolveSkillRoot("demo", readContext));
            assertTrue(repo.readSkillFile("demo", "SKILL.md", readContext).contains("# B"));

            assertTrue(repo.writeSkillFile("demo", "note.txt", "target-b", writeContext));
            assertTrue(Files.exists(last.resolve("note.txt")));
            assertFalse(Files.exists(first.resolve("note.txt")));

            assertTrue(repo.deleteSkillFile("demo", "marker.txt", deleteFileContext));
            assertFalse(Files.exists(last.resolve("marker.txt")));
            assertTrue(Files.exists(first.resolve("marker.txt")));

            AgentSkill updated =
                    new AgentSkill(
                            "demo",
                            "B updated description.",
                            "# Updated B",
                            Map.of("notes.txt", "updated-b"));
            assertTrue(repo.save(List.of(updated), true, saveContext));
            assertTrue(Files.readString(last.resolve("SKILL.md")).contains("# Updated B"));
            assertTrue(Files.readString(first.resolve("SKILL.md")).contains("# A"));

            assertTrue(repo.delete("demo", deleteContext));
            assertFalse(Files.exists(last));
            assertTrue(Files.exists(first.resolve("SKILL.md")));
        }

        @Test
        void deleteRefusesRepositoryRootSkillOnRemoteFilesystem() {
            InMemoryStore store = new InMemoryStore();
            RemoteFilesystem remote = new RemoteFilesystem(store, List.of("test-ns"));
            RuntimeContext ctx = RuntimeContext.empty();
            remote.uploadFiles(
                    ctx,
                    List.of(
                            Map.entry(
                                    "/skills/SKILL.md",
                                    skillMd("root", "Root description here.", "# Root")
                                            .getBytes(StandardCharsets.UTF_8)),
                            Map.entry(
                                    "/skills/lint/SKILL.md",
                                    skillMd("lint", "Lint description here.", "# Lint")
                                            .getBytes(StandardCharsets.UTF_8)),
                            Map.entry(
                                    "/skills/lint/guide.txt",
                                    "lint guide".getBytes(StandardCharsets.UTF_8))));

            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(remote, "skills", "test", true);

            assertEquals(2, repo.getAllSkills(ctx).size());
            assertFalse(repo.delete("root", ctx));
            assertTrue(remote.exists(ctx, "/skills/SKILL.md"));
            assertTrue(remote.exists(ctx, "/skills/lint/SKILL.md"));
            assertEquals(
                    Optional.of("lint guide"), repo.resourcesFor("lint", ctx).read("guide.txt"));
            assertFalse(remote.exists(ctx, "/skills/.archive"));
        }

        @Test
        void deleteRefusesRepositoryRootSkillOnLocalFilesystem() throws IOException {
            Files.createDirectories(workspace.resolve("skills"));
            Files.writeString(
                    workspace.resolve("skills/SKILL.md"),
                    skillMd("root", "Root description here.", "# Root"));
            writeSkillAt("skills/lint", "Lint description here.", "# Lint");
            writeResource("skills/lint/guide.txt", "lint guide");
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);

            assertEquals(2, repo.getAllSkills().size());
            assertFalse(repo.delete("root"));
            assertTrue(Files.exists(workspace.resolve("skills/SKILL.md")));
            assertTrue(Files.exists(workspace.resolve("skills/lint/SKILL.md")));
            assertEquals(
                    "lint guide", Files.readString(workspace.resolve("skills/lint/guide.txt")));
            assertFalse(Files.exists(workspace.resolve("skills/.archive")));
        }

        @Test
        void deleteReparentsOutermostDescendantSubtreesBeforeArchivingParent() throws IOException {
            Path parent =
                    writeSkillAt("skills/subgroup/parent", "Parent description here.", "# Parent");
            writeResource("skills/subgroup/parent/guide.txt", "parent guide");
            writeSkillAt("skills/subgroup/parent/child", "Child description here.", "# Child");
            writeResource("skills/subgroup/parent/child/guide.txt", "child guide");
            writeSkillAt(
                    "skills/subgroup/parent/child/grandchild",
                    "Grandchild description here.",
                    "# Grandchild");
            writeSkillAt(
                    "skills/subgroup/parent/category/orphan",
                    "Orphan description here.",
                    "# Orphan");
            writeResource("skills/subgroup/parent/category/orphan/data.txt", "orphan data");
            Path sibling = writeSkillAt("skills/sibling", "Sibling description here.", "# Sibling");
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);
            RuntimeContext ctx = RuntimeContext.empty();

            assertTrue(repo.delete("parent", ctx));

            Path movedChild = workspace.resolve("skills/subgroup/child");
            Path movedOrphan = workspace.resolve("skills/subgroup/category/orphan");
            assertFalse(Files.exists(parent));
            assertTrue(Files.exists(movedChild.resolve("SKILL.md")));
            assertTrue(Files.exists(movedChild.resolve("guide.txt")));
            assertTrue(Files.exists(movedChild.resolve("grandchild/SKILL.md")));
            assertTrue(Files.exists(movedOrphan.resolve("SKILL.md")));
            assertTrue(Files.exists(movedOrphan.resolve("data.txt")));
            assertTrue(Files.exists(sibling.resolve("SKILL.md")));

            try (var archiveDirs = Files.list(workspace.resolve("skills/.archive"))) {
                Path archived =
                        archiveDirs
                                .filter(path -> path.getFileName().toString().startsWith("parent-"))
                                .findFirst()
                                .orElseThrow();
                assertTrue(Files.exists(archived.resolve("SKILL.md")));
                assertTrue(Files.exists(archived.resolve("guide.txt")));
                assertFalse(Files.exists(archived.resolve("child")));
                assertFalse(Files.exists(archived.resolve("category/orphan/SKILL.md")));
            }

            List<String> names = repo.getAllSkillNames();
            assertFalse(names.contains("parent"));
            assertTrue(names.containsAll(List.of("child", "grandchild", "orphan", "sibling")));
            assertEquals(
                    Optional.of("child guide"), repo.resourcesFor("child", ctx).read("guide.txt"));
        }

        @Test
        void deleteRefusesReparentingWhenDestinationExistsWithoutMovingAnything()
                throws IOException {
            Path parent =
                    writeSkillAt("skills/subgroup/parent", "Parent description here.", "# Parent");
            Path freeChild =
                    writeSkillAt(
                            "skills/subgroup/parent/child-a",
                            "Free child description here.",
                            "# Free child");
            Path blockedChild =
                    writeSkillAt(
                            "skills/subgroup/parent/z-collision",
                            "Blocked child description here.",
                            "# Blocked child");
            Path existing =
                    writeSkillAt(
                            "skills/subgroup/z-collision",
                            "Existing description here.",
                            "# Existing");
            String existingManifest = Files.readString(existing.resolve("SKILL.md"));
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "test", true);

            assertFalse(repo.delete("parent", RuntimeContext.empty()));

            assertTrue(Files.exists(parent.resolve("SKILL.md")));
            assertTrue(Files.exists(freeChild.resolve("SKILL.md")));
            assertTrue(Files.exists(blockedChild.resolve("SKILL.md")));
            assertEquals(existingManifest, Files.readString(existing.resolve("SKILL.md")));
            assertFalse(Files.exists(workspace.resolve("skills/subgroup/child-a")));
            assertFalse(Files.exists(workspace.resolve("skills/.archive")));
        }

        @Test
        void deleteRollsBackMovedDescendantWhenArchiveMoveFails() throws IOException {
            Path parent =
                    writeSkillAt("skills/subgroup/parent", "Parent description here.", "# Parent");
            Path child =
                    writeSkillAt(
                            "skills/subgroup/parent/child", "Child description here.", "# Child");
            writeResource("skills/subgroup/parent/child/guide.txt", "child guide");
            FailingMoveFilesystem failingFs = new FailingMoveFilesystem(workspace, 2);
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(failingFs, "skills", "test", true);

            assertFalse(repo.delete("parent", RuntimeContext.empty()));

            assertTrue(Files.exists(parent.resolve("SKILL.md")));
            assertTrue(Files.exists(child.resolve("SKILL.md")));
            assertEquals("child guide", Files.readString(child.resolve("guide.txt")));
            assertFalse(Files.exists(workspace.resolve("skills/subgroup/child")));
            assertFalse(Files.exists(workspace.resolve("skills/.archive")));
        }

        @Test
        void deleteRollsBackPreviousDescendantMoveWhenNextMoveFails() throws IOException {
            Path parent =
                    writeSkillAt("skills/subgroup/parent", "Parent description here.", "# Parent");
            Path firstChild =
                    writeSkillAt(
                            "skills/subgroup/parent/child-a",
                            "First child description here.",
                            "# First child");
            Path secondChild =
                    writeSkillAt(
                            "skills/subgroup/parent/child-b",
                            "Second child description here.",
                            "# Second child");
            FailingMoveFilesystem failingFs = new FailingMoveFilesystem(workspace, 2);
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(failingFs, "skills", "test", true);

            assertFalse(repo.delete("parent", RuntimeContext.empty()));

            assertTrue(Files.exists(parent.resolve("SKILL.md")));
            assertTrue(Files.exists(firstChild.resolve("SKILL.md")));
            assertTrue(Files.exists(secondChild.resolve("SKILL.md")));
            assertFalse(Files.exists(workspace.resolve("skills/subgroup/child-a")));
            assertFalse(Files.exists(workspace.resolve("skills/.archive")));
        }

        @Test
        void resourcesForReusesSelectedRootsWithoutRescanningForEachSkill() throws IOException {
            String[] names = {"alpha", "beta", "gamma", "delta"};
            for (String name : names) {
                writeSkillAt("skills/" + name, name + " description here.", "# " + name);
            }
            writeSkillAt("skills/category/nested", "Nested description here.", "# Nested");

            CountingFilesystem countingFilesystem = new CountingFilesystem(workspace);
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(countingFilesystem, "skills");
            RuntimeContext ctx = RuntimeContext.empty();

            List<AgentSkill> discovered = repo.getAllSkills(ctx);
            assertEquals(5, discovered.size());
            assertEquals(1, countingFilesystem.globCalls);
            assertEquals(5, countingFilesystem.readCalls);

            for (AgentSkill skill : discovered) {
                assertNotNull(repo.resourcesFor(skill.getName(), ctx));
            }

            assertEquals(1, countingFilesystem.globCalls);
            assertEquals(5, countingFilesystem.readCalls);
        }

        @Test
        void nestedSkillResolutionHonorsTheRuntimeContextNamespace() throws IOException {
            NamespaceFactory nsf =
                    rc -> {
                        String tenant = rc != null ? (String) rc.get("tenant") : null;
                        return tenant != null ? List.of("tenants", tenant) : List.of();
                    };
            LocalFilesystem nsFs = new LocalFilesystem(workspace, false, 64, nsf);

            Path aliceDir = workspace.resolve("tenants/alice/skills/category/alice-dir");
            Path bobDir = workspace.resolve("tenants/bob/skills/category/bob-dir");
            Files.createDirectories(aliceDir);
            Files.createDirectories(bobDir);
            Files.writeString(
                    aliceDir.resolve("SKILL.md"),
                    skillMd("shared-skill", "Alice skill desc.", "# Alice"));
            Files.writeString(aliceDir.resolve("reference.txt"), "alice", StandardCharsets.UTF_8);
            Files.writeString(
                    bobDir.resolve("SKILL.md"),
                    skillMd("shared-skill", "Bob skill desc.", "# Bob"));
            Files.writeString(bobDir.resolve("reference.txt"), "bob", StandardCharsets.UTF_8);

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(nsFs, "skills");
            RuntimeContext aliceCtx = RuntimeContext.builder().put("tenant", "alice").build();
            RuntimeContext bobCtx = RuntimeContext.builder().put("tenant", "bob").build();

            assertEquals("Alice skill desc.", repo.getAllSkills(aliceCtx).get(0).getDescription());
            assertEquals("Bob skill desc.", repo.getAllSkills(bobCtx).get(0).getDescription());
            assertEquals(
                    Optional.of("alice"),
                    repo.resourcesFor("shared-skill", aliceCtx).read("reference.txt"));
            assertEquals(
                    Optional.of("bob"),
                    repo.resourcesFor("shared-skill", bobCtx).read("reference.txt"));
        }
    }

    // =========================================================================
    //  Write path
    // =========================================================================

    @Nested
    class WritePath {

        @Test
        void writableDefaultsToFalseUnlessOptedIn() {
            WorkspaceSkillRepository ro = new WorkspaceSkillRepository(fs, "skills");
            assertFalse(ro.isWriteable());
            // Save returns false (no-op) when read-only.
            AgentSkill s =
                    new AgentSkill(
                            "x", "Description long enough for validator.", "# X\nBody", null);
            assertFalse(ro.save(List.of(s), false));
        }

        @Test
        void saveAndLoadRoundTrip() throws IOException {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "wkspace", true);
            AgentSkill s =
                    new AgentSkill(
                            "csv-sum",
                            "Sum a CSV column and write the total to a file.",
                            "# CSV Sum\n\nUse awk to sum column.\n",
                            null);
            assertTrue(repo.save(List.of(s), false));

            Path skillMd = workspace.resolve("skills/csv-sum/SKILL.md");
            assertTrue(Files.isRegularFile(skillMd));
            String text = Files.readString(skillMd);
            assertTrue(text.startsWith("---"));
            assertTrue(text.contains("name: csv-sum"));
            assertTrue(text.contains("# CSV Sum"));

            AgentSkill loaded = repo.getSkill("csv-sum");
            assertNotNull(loaded);
            assertEquals("csv-sum", loaded.getName());
            assertEquals("wkspace", loaded.getSource());
        }

        @Test
        void saveRefusesDuplicateUnlessForce() {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "wkspace", true);
            AgentSkill v1 =
                    new AgentSkill("dup", "First version description here.", "# v1\nBody", null);
            AgentSkill v2 =
                    new AgentSkill("dup", "Second version description here.", "# v2\nBody", null);

            assertTrue(repo.save(List.of(v1), false));
            assertFalse(repo.save(List.of(v2), false));
            assertTrue(repo.save(List.of(v2), true));

            AgentSkill loaded = repo.getSkill("dup");
            assertTrue(loaded.getSkillContent().contains("# v2"));
        }

        @Test
        void deleteArchivesUnderArchivePrefix() throws IOException {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "wkspace", true);
            AgentSkill s =
                    new AgentSkill(
                            "to-archive", "Will be archived shortly.", "# To Archive\nBody", null);
            assertTrue(repo.save(List.of(s), false));
            assertTrue(repo.skillExists("to-archive"));

            assertTrue(repo.delete("to-archive"));
            assertFalse(repo.skillExists("to-archive"));

            // Original dir gone; archive subtree present with the moved skill.
            assertFalse(Files.exists(workspace.resolve("skills/to-archive")));
            Path archive = workspace.resolve("skills/.archive");
            assertTrue(Files.isDirectory(archive));
            try (var stream = Files.list(archive)) {
                assertTrue(stream.findAny().isPresent());
            }
        }

        @Test
        void writeAndReadAndDeleteSkillFile() {
            WorkspaceSkillRepository repo =
                    new WorkspaceSkillRepository(fs, "skills", "wkspace", true);
            AgentSkill s =
                    new AgentSkill(
                            "with-files", "Has sub-files for testing.", "# With Files\nBody", null);
            assertTrue(repo.save(List.of(s), false));

            assertTrue(repo.writeSkillFile("with-files", "scripts/run.py", "print('hi')\n"));
            String content = repo.readSkillFile("with-files", "scripts/run.py");
            assertEquals("print('hi')\n", content);

            assertTrue(repo.deleteSkillFile("with-files", "scripts/run.py"));
            assertNull(repo.readSkillFile("with-files", "scripts/run.py"));
        }

        @Test
        void subFileOpsRejectedWhenNotWritable() {
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            assertFalse(repo.writeSkillFile("any", "scripts/x.py", "body"));
            assertFalse(repo.deleteSkillFile("any", "scripts/x.py"));
        }

        @Test
        void setWriteableToggles() {
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            assertFalse(repo.isWriteable());
            repo.setWriteable(true);
            assertTrue(repo.isWriteable());
            repo.setWriteable(false);
            assertFalse(repo.isWriteable());
        }
    }

    // =========================================================================
    //  Lazy resources
    // =========================================================================

    @Nested
    class LazyResources {

        @Test
        void readReturnsFileContents() throws IOException {
            writeSkill("alpha", "Alpha skill desc.", "# Alpha");
            writeResource("skills/alpha/references/guide.md", "## Guide\nDetails here.");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            SkillResources res = repo.resourcesFor("alpha", RuntimeContext.empty());
            Optional<String> g = res.read("references/guide.md");
            assertTrue(g.isPresent());
            assertEquals("## Guide\nDetails here.", g.get());
        }

        @Test
        void readMissingReturnsEmpty() throws IOException {
            writeSkill("alpha", "Alpha skill desc.", "# Alpha");
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");

            SkillResources res = repo.resourcesFor("alpha", RuntimeContext.empty());
            assertTrue(res.read("does-not-exist.txt").isEmpty());
        }

        @Test
        void readRejectsPathTraversal() throws IOException {
            writeSkill("alpha", "Alpha skill desc.", "# Alpha");
            // Create a sibling file that traversal might otherwise reach.
            writeResource("skills/secret.txt", "secret");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            SkillResources res = repo.resourcesFor("alpha", RuntimeContext.empty());

            assertTrue(res.read("../secret.txt").isEmpty());
            assertTrue(res.read("/etc/passwd").isEmpty());
        }

        @Test
        void listEnumeratesResourcesExcludingSkillMd() throws IOException {
            writeSkill("alpha", "Alpha skill desc.", "# Alpha");
            writeResource("skills/alpha/references/guide.md", "guide");
            writeResource("skills/alpha/scripts/run.py", "print");

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            SkillResources res = repo.resourcesFor("alpha", RuntimeContext.empty());
            List<String> all = res.list();

            assertTrue(all.contains("references/guide.md"));
            assertTrue(all.contains("scripts/run.py"));
            assertFalse(all.contains("SKILL.md"));
        }

        @Test
        void emptyOrNullSkillNameReturnsEmptyAccessor() {
            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(fs, "skills");
            assertTrue(repo.resourcesFor(null, RuntimeContext.empty()).list().isEmpty());
            assertTrue(repo.resourcesFor("", RuntimeContext.empty()).list().isEmpty());
        }
    }

    // =========================================================================
    //  Namespace switching
    // =========================================================================

    @Nested
    class NamespaceSwitching {

        @Test
        void differentRuntimeContextSeesDifferentSkills() throws IOException {
            NamespaceFactory nsf =
                    rc -> {
                        String tenant = rc != null ? (String) rc.get("tenant") : null;
                        return tenant != null ? List.of("tenants", tenant) : List.of();
                    };
            LocalFilesystem nsFs = new LocalFilesystem(workspace, false, 64, nsf);

            // tenant=alice: skills/alice-skill/
            Files.createDirectories(workspace.resolve("tenants/alice/skills/alice-skill"));
            Files.writeString(
                    workspace.resolve("tenants/alice/skills/alice-skill/SKILL.md"),
                    skillMd("alice-skill", "Alice's skill.", "# Alice"));

            // tenant=bob: skills/bob-skill/
            Files.createDirectories(workspace.resolve("tenants/bob/skills/bob-skill"));
            Files.writeString(
                    workspace.resolve("tenants/bob/skills/bob-skill/SKILL.md"),
                    skillMd("bob-skill", "Bob's skill.", "# Bob"));

            WorkspaceSkillRepository repo = new WorkspaceSkillRepository(nsFs, "skills");

            RuntimeContext aliceCtx = RuntimeContext.builder().put("tenant", "alice").build();
            List<AgentSkill> alice = repo.getAllSkills(aliceCtx);
            assertEquals(1, alice.size());
            assertEquals("alice-skill", alice.get(0).getName());

            RuntimeContext bobCtx = RuntimeContext.builder().put("tenant", "bob").build();
            List<AgentSkill> bob = repo.getAllSkills(bobCtx);
            assertEquals(1, bob.size());
            assertEquals("bob-skill", bob.get(0).getName());
        }
    }

    // =========================================================================
    //  Static helper: hasMetadataAncestor
    // =========================================================================

    @Nested
    class HasMetadataAncestor {

        @Test
        void detectsUnderscoreAndDotChildren() {
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "/foo/skills/_drafts/x/SKILL.md", "skills"));
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "/foo/skills/.archive/x/SKILL.md", "skills"));
            assertFalse(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "/foo/skills/real/SKILL.md", "skills"));
        }

        @Test
        void worksWithoutLeadingSlash() {
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/_drafts/x/SKILL.md", "skills"));
            assertFalse(
                    WorkspaceSkillRepository.hasMetadataAncestor("skills/real/SKILL.md", "skills"));
        }

        @Test
        void specialCasesBaseDotAndEmpty() {
            // With base="." the marker "/./" never matches; fall back to first-segment check.
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "/.skills-cache/git/foo/SKILL.md", "."));
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            ".skills-cache/git/foo/SKILL.md", ""));
            assertFalse(WorkspaceSkillRepository.hasMetadataAncestor("skills/real/SKILL.md", "."));
        }

        @Test
        void detectsMetadataDirectoriesAtNestedDepths() {
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/category/_drafts/x/SKILL.md", "skills"));
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "/foo/skills/category/.archive/x/SKILL.md", "skills"));
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/category/.hidden/x/SKILL.md", "."));
            assertFalse(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/category/real/SKILL.md", "skills"));
        }

        @Test
        void acceptsEquivalentBaseSpellings() {
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/.archive/hidden/SKILL.md", "./skills"));
            assertTrue(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/_drafts/hidden/SKILL.md", "./skills//"));
            assertFalse(
                    WorkspaceSkillRepository.hasMetadataAncestor(
                            "skills/direct/SKILL.md", "./skills/"));
        }
    }

    // =========================================================================
    //  Helpers
    // =========================================================================

    private void writeSkill(String name, String description, String body) throws IOException {
        writeSkillAt("skills/" + name, description, body);
    }

    private Path writeSkillAt(String relativeDir, String description, String body)
            throws IOException {
        Path dir = workspace.resolve(relativeDir);
        Files.createDirectories(dir);
        String name = dir.getFileName().toString();
        Files.writeString(dir.resolve("SKILL.md"), skillMd(name, description, body));
        return dir;
    }

    private static String skillMd(String name, String description, String body) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body;
    }

    private void writeResource(String relativePath, String content) throws IOException {
        Path target = workspace.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }

    private static final class CountingFilesystem extends LocalFilesystem {
        private int globCalls;
        private int readCalls;

        private CountingFilesystem(Path root) {
            super(root);
        }

        @Override
        public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
            globCalls++;
            return super.glob(runtimeContext, pattern, path);
        }

        @Override
        public ReadResult read(
                RuntimeContext runtimeContext, String filePath, int offset, int limit) {
            readCalls++;
            return super.read(runtimeContext, filePath, offset, limit);
        }
    }

    private static final class FailingMoveFilesystem extends LocalFilesystem {
        private final int failOnMove;
        private int moveCalls;

        private FailingMoveFilesystem(Path root, int failOnMove) {
            super(root);
            this.failOnMove = failOnMove;
        }

        @Override
        public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
            moveCalls++;
            if (moveCalls == failOnMove) {
                return WriteResult.fail("Injected move failure");
            }
            return super.move(runtimeContext, fromPath, toPath);
        }
    }
}
