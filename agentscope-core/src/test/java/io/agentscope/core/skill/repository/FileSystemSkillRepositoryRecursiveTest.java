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
package io.agentscope.core.skill.repository;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.util.SkillFileSystemHelper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("unit")
class FileSystemSkillRepositoryRecursiveTest {

    @TempDir Path tempDir;

    private Path baseDir;

    @BeforeEach
    void setUp() throws IOException {
        baseDir = tempDir.resolve("skills");
        Files.createDirectories(baseDir);
    }

    @Test
    void scanSubdirIsOptInAndDefaultsToSingleLevelDiscovery() throws IOException {
        writeSkillAt(baseDir.resolve("flat"), "flat", "flat body");
        writeSkillAt(baseDir.resolve("category/deep"), "deep", "deep body");

        FileSystemSkillRepository repository = new FileSystemSkillRepository(baseDir);

        assertFalse(repository.isScanSubdir());
        assertEquals(
                FileSystemSkillRepository.DEFAULT_MAX_SCAN_DEPTH, repository.getMaxScanDepth());
        assertEquals(List.of("flat"), skillNames(repository.getAllSkills()));
        assertEquals(List.of("flat"), repository.getAllSkillNames());
        assertFalse(repository.skillExists("deep"));
        assertThrows(IllegalArgumentException.class, () -> repository.getSkill("deep"));

        FileSystemSkillRepository scanWithDefaults =
                new FileSystemSkillRepository(baseDir, true, null, false, true);
        assertTrue(scanWithDefaults.isScanSubdir());
        assertEquals(
                FileSystemSkillRepository.DEFAULT_MAX_SCAN_DEPTH,
                scanWithDefaults.getMaxScanDepth());
    }

    @Test
    void recursiveDiscoveryIsDeterministicAndStampsNestedOriginDir() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("zeta/team-work"), "zeta-skill", "zeta body");
        writeSkillAt(baseDir.resolve("flat"), "flat", "flat body");
        writeSkillAt(baseDir.resolve("alpha/category/beta"), "alpha-skill", "alpha body");

        FileSystemSkillRepository repository = recursiveRepository(5);

        assertTrue(repository.isScanSubdir());
        assertEquals(5, repository.getMaxScanDepth());
        assertEquals(
                List.of("alpha-skill", "flat", "zeta-skill"),
                skillNames(repository.getAllSkills()));
        assertEquals(List.of("alpha-skill", "flat", "zeta-skill"), repository.getAllSkillNames());
        AgentSkill skill = repository.getSkill("zeta-skill");
        assertNotNull(skill);
        assertEquals(nested.toAbsolutePath().normalize(), skill.getOriginDir().orElseThrow());
        assertTrue(repository.skillExists("zeta-skill"));
    }

    @Test
    void maxScanDepthIsInclusiveAndCountsSkillDirectories() throws IOException {
        writeSkillAt(baseDir.resolve("one"), "one", "one body");
        writeSkillAt(baseDir.resolve("a/two"), "two", "two body");
        writeSkillAt(baseDir.resolve("a/b/three"), "three", "three body");
        writeSkillAt(baseDir.resolve("a/b/c/four"), "four", "four body");

        assertEquals(List.of("two", "one"), skillNames(recursiveRepository(2).getAllSkills()));
        assertEquals(
                List.of("three", "two", "one"), skillNames(recursiveRepository(3).getAllSkills()));
        assertEquals(List.of("one"), skillNames(recursiveRepository(1).getAllSkills()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new FileSystemSkillRepository(baseDir, true, null, false, true, 0));
    }

    @Test
    void recursiveDiscoverySkipsHiddenDirectoriesButKeepsUnderscoreSkills() throws IOException {
        writeSkillAt(baseDir.resolve(".hidden/top-hidden"), "top-hidden", "hidden body");
        writeSkillAt(
                baseDir.resolve("category/.nested-hidden/nested-hidden"),
                "nested-hidden",
                "hidden body");
        writeSkillAt(baseDir.resolve("category/visible"), "visible", "visible body");
        writeSkillAt(baseDir.resolve("category/_drafts/underscore"), "underscore", "draft body");

        assertEquals(
                List.of("underscore", "visible"),
                skillNames(recursiveRepository(5).getAllSkills()));
    }

    @Test
    void aDiscoveredSkillDirectoryIsNotDescendedInto() throws IOException {
        writeSkillAt(baseDir.resolve("category/parent"), "parent", "parent body");
        writeSkillAt(
                baseDir.resolve("category/parent/examples/template"),
                "nested-template",
                "template body");

        assertEquals(List.of("parent"), skillNames(recursiveRepository(5).getAllSkills()));
    }

    @Test
    void malformedManifestDoesNotHideOtherSkills() throws IOException {
        Path broken = Files.createDirectories(baseDir.resolve("category/broken"));
        Files.writeString(
                broken.resolve("SKILL.md"),
                "---\ndescription: missing name\n---\nbody",
                StandardCharsets.UTF_8);
        writeSkillAt(baseDir.resolve("category/good"), "good", "good body");

        FileSystemSkillRepository repository = recursiveRepository(5);

        assertEquals(List.of("good"), skillNames(repository.getAllSkills()));
        assertEquals(List.of("good"), repository.getAllSkillNames());
    }

    @Test
    void nestedSymbolicLinksAreNotFollowedButTopLevelSkillLinksStillWork() throws IOException {
        Path outsideBase = Files.createDirectories(tempDir.resolve("outside-skills"));
        Path topTarget = writeSkillAt(outsideBase.resolve("top-target"), "linked-top", "top body");
        Path nestedTarget =
                writeSkillAt(outsideBase.resolve("nested-target"), "linked-nested", "nested body");
        writeSkillAt(baseDir.resolve("category/visible"), "visible", "visible body");
        Files.createDirectories(baseDir.resolve("category"));

        try {
            Files.createSymbolicLink(baseDir.resolve("linked-top"), topTarget);
            Files.createSymbolicLink(baseDir.resolve("category/linked-nested"), nestedTarget);
            Files.createSymbolicLink(baseDir.resolve("category/loop"), baseDir);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "Symbolic links are not available: " + e.getMessage());
        }

        assertEquals(
                List.of("visible", "linked-top"),
                skillNames(recursiveRepository(5).getAllSkills()));
        assertEquals(
                List.of("linked-top"),
                skillNames(new FileSystemSkillRepository(baseDir).getAllSkills()));
    }

    @Test
    void recursiveCacheReusesInvalidatesAndEvictsNestedSkills() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("category/cached"), "cached", "first body");
        Path manifest = nested.resolve("SKILL.md");
        FileSystemSkillRepository repository = recursiveRepository(5);

        AgentSkill first = repository.getSkill("cached");
        AgentSkill second = repository.getSkill("cached");
        assertSame(first, second);

        Files.writeString(
                manifest,
                Files.readString(manifest, StandardCharsets.UTF_8) + "\nchanged body",
                StandardCharsets.UTF_8);
        Files.setLastModifiedTime(manifest, FileTime.from(Instant.now().plusSeconds(5)));
        AgentSkill changed = repository.getSkill("cached");
        assertNotSame(first, changed);
        assertTrue(changed.getSkillContent().contains("changed body"));

        String originalContent = Files.readString(manifest, StandardCharsets.UTF_8);
        FileTime originalMtime = Files.getLastModifiedTime(manifest);
        SkillFileSystemHelper.deleteDirectory(nested);
        assertTrue(repository.getAllSkills().isEmpty());

        Files.createDirectories(nested);
        Files.writeString(manifest, originalContent, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(manifest, originalMtime);
        AgentSkill recreated = repository.getSkill("cached");
        assertNotNull(recreated);
        assertNotSame(changed, recreated);
    }

    @Test
    void recursiveModeHonorsLazyAndEagerResourceLoading() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("category/lazy"), "lazy", "lazy body");
        Path resource = Files.createDirectories(nested.resolve("references")).resolve("guide.md");
        Files.writeString(resource, "guide content", StandardCharsets.UTF_8);

        FileSystemSkillRepository lazyRepository =
                new FileSystemSkillRepository(baseDir, true, null, true, true, 5);
        AgentSkill lazySkill = lazyRepository.getSkill("lazy");
        assertNotNull(lazySkill);
        assertTrue(lazySkill.getResources().isEmpty());
        assertEquals(nested.toAbsolutePath().normalize(), lazySkill.getOriginDir().orElseThrow());

        AgentSkill eagerSkill = recursiveRepository(5).getSkill("lazy");
        assertNotNull(eagerSkill);
        assertEquals("guide content", eagerSkill.getResources().get("references/guide.md"));
    }

    @Test
    void nestedSkillLifecycleUsesItsActualDirectory() throws IOException {
        Path nested =
                writeSkillAt(baseDir.resolve("category/team/nested-dir"), "nested-name", "old");
        Path flatDuplicate = baseDir.resolve("nested-name");
        FileSystemSkillRepository repository = recursiveRepository(5);

        AgentSkill current = repository.getSkill("nested-name");
        assertNotNull(current);
        AgentSkill updated = current.toBuilder().skillContent("new body").build();
        assertTrue(repository.save(List.of(updated), true));
        assertTrue(Files.isDirectory(nested));
        assertFalse(Files.exists(flatDuplicate));
        assertTrue(repository.getSkill("nested-name").getSkillContent().contains("new body"));
        assertFalse(repository.save(List.of(updated), false));

        AgentSkill created =
                AgentSkill.builder()
                        .name("fresh")
                        .description("fresh description")
                        .skillContent("fresh body")
                        .build();
        assertTrue(repository.save(List.of(created), false));
        assertTrue(Files.isRegularFile(baseDir.resolve("fresh/SKILL.md")));

        assertTrue(repository.delete("nested-name"));
        assertFalse(Files.exists(nested));
        assertFalse(repository.skillExists("nested-name"));
        assertTrue(repository.skillExists("fresh"));
    }

    @Test
    void forcedSaveOfLazyNestedSkillPreservesUnloadedResources() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("category/lint"), "lint", "old body");
        Path guide = nested.resolve("guide.txt");
        byte[] originalGuide = new byte[] {1, 2, 3, 42, -1};
        Files.write(guide, originalGuide);
        FileSystemSkillRepository repository =
                new FileSystemSkillRepository(baseDir, true, null, true, true, 5);

        AgentSkill loaded = repository.getSkill("lint");
        assertNotNull(loaded);
        assertFalse(loaded.isResourcesLoaded());
        assertTrue(loaded.getResources().isEmpty());

        AgentSkill updated = loaded.toBuilder().skillContent("updated body").build();
        assertFalse(updated.isResourcesLoaded());
        assertTrue(repository.save(List.of(updated), true));

        assertTrue(Files.readString(nested.resolve("SKILL.md")).contains("updated body"));
        assertArrayEquals(originalGuide, Files.readAllBytes(guide));
    }

    @Test
    void forcedSaveOfLazyTopLevelSkillPreservesUnloadedResourcesWithScanSubdirDisabled()
            throws IOException {
        Path lint = writeSkillAt(baseDir.resolve("lint"), "lint", "old body");
        Path guide = lint.resolve("guide.txt");
        Files.writeString(guide, "guide bytes", StandardCharsets.UTF_8);
        FileSystemSkillRepository repository =
                new FileSystemSkillRepository(baseDir, true, null, true, false);

        AgentSkill loaded = repository.getSkill("lint");
        assertNotNull(loaded);
        assertFalse(loaded.isResourcesLoaded());
        assertTrue(
                repository.save(
                        List.of(loaded.toBuilder().skillContent("updated body").build()), true));

        assertTrue(Files.readString(lint.resolve("SKILL.md")).contains("updated body"));
        assertEquals("guide bytes", Files.readString(guide));
    }

    @Test
    void explicitResourceReplacementOnLazySkillStillDeletesOldResources() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("category/lint"), "lint", "old body");
        Path guide = nested.resolve("guide.txt");
        Files.writeString(guide, "old guide", StandardCharsets.UTF_8);
        FileSystemSkillRepository repository =
                new FileSystemSkillRepository(baseDir, true, null, true, true, 5);
        AgentSkill loaded = repository.getSkill("lint");

        AgentSkill replaced =
                loaded.toBuilder().resources(Map.of("new.txt", "new resource")).build();
        assertTrue(replaced.isResourcesLoaded());
        assertTrue(repository.save(List.of(replaced), true));

        assertFalse(Files.exists(guide));
        assertEquals("new resource", Files.readString(nested.resolve("new.txt")));
    }

    @Test
    void forcedSaveRefusesToDeleteCategoryDirectoryThatIsNotTheMatchingSkill() throws IOException {
        Path nested = writeSkillAt(baseDir.resolve("tools/lint"), "lint", "lint body");
        Path resource = Files.createDirectories(nested.resolve("scripts")).resolve("run.sh");
        Files.writeString(resource, "echo lint", StandardCharsets.UTF_8);
        String originalManifest =
                Files.readString(nested.resolve("SKILL.md"), StandardCharsets.UTF_8);

        AgentSkill categoryCollision =
                AgentSkill.builder()
                        .name("tools")
                        .description("A new skill using the category directory name")
                        .skillContent("new body")
                        .build();
        FileSystemSkillRepository repository = recursiveRepository(5);

        assertFalse(repository.save(List.of(categoryCollision), true));

        assertEquals(
                originalManifest,
                Files.readString(nested.resolve("SKILL.md"), StandardCharsets.UTF_8));
        assertEquals("echo lint", Files.readString(resource, StandardCharsets.UTF_8));
        assertFalse(Files.exists(baseDir.resolve("tools/SKILL.md")));
        assertEquals(List.of("lint"), skillNames(repository.getAllSkills()));
    }

    @Test
    void recursiveDuplicateSelectionUsesLastMatchForLookupSaveAndDelete() throws IOException {
        Path first =
                writeSkillAt(baseDir.resolve("a/demo"), "demo", "A description here.", "A body");
        Path last =
                writeSkillAt(baseDir.resolve("b/demo"), "demo", "B description here.", "B body");
        FileSystemSkillRepository repository = recursiveRepository(5);

        assertEquals(
                List.of("A description here.", "B description here."),
                repository.getAllSkills().stream().map(AgentSkill::getDescription).toList());
        assertEquals("B description here.", repository.getSkill("demo").getDescription());
        assertEquals(
                "B description here.",
                SkillFileSystemHelper.loadSkill(baseDir, "demo", "source", false, true, 5)
                        .getDescription());

        AgentSkill updated =
                repository.getSkill("demo").toBuilder().skillContent("B updated").build();
        assertTrue(repository.save(List.of(updated), true));
        assertTrue(Files.readString(last.resolve("SKILL.md")).contains("B updated"));
        assertFalse(Files.readString(first.resolve("SKILL.md")).contains("B updated"));

        assertTrue(repository.delete("demo"));
        assertFalse(Files.exists(last));
        assertTrue(Files.exists(first.resolve("SKILL.md")));
        assertEquals("A description here.", repository.getSkill("demo").getDescription());
    }

    @Test
    void invalidLastManifestIsNotSelectedAsLastValidMatch() throws IOException {
        Path valid =
                writeSkillAt(baseDir.resolve("a/demo"), "demo", "A description here.", "A body");
        Path invalid = Files.createDirectories(baseDir.resolve("b/demo"));
        String invalidMarkdown = "---\nname: demo\n---\ninvalid body";
        Files.writeString(invalid.resolve("SKILL.md"), invalidMarkdown, StandardCharsets.UTF_8);
        FileSystemSkillRepository repository = recursiveRepository(5);

        assertEquals(List.of("demo"), skillNames(repository.getAllSkills()));
        assertEquals("A description here.", repository.getSkill("demo").getDescription());
        assertEquals(
                "A description here.",
                SkillFileSystemHelper.loadSkill(baseDir, "demo", "source", false, true, 5)
                        .getDescription());

        AgentSkill updated =
                repository.getSkill("demo").toBuilder().skillContent("A updated").build();
        assertTrue(repository.save(List.of(updated), true));
        assertTrue(Files.readString(valid.resolve("SKILL.md")).contains("A updated"));
        assertEquals(
                invalidMarkdown,
                Files.readString(invalid.resolve("SKILL.md"), StandardCharsets.UTF_8));

        assertTrue(repository.delete("demo"));
        assertFalse(Files.exists(valid));
        assertTrue(Files.exists(invalid.resolve("SKILL.md")));
    }

    @Test
    void nonRecursiveDuplicateSelectionUsesLastMatchForLookupSaveAndDelete() throws IOException {
        Path first =
                writeSkillAt(baseDir.resolve("a-demo"), "demo", "A description here.", "A body");
        Path last =
                writeSkillAt(baseDir.resolve("b-demo"), "demo", "B description here.", "B body");
        FileSystemSkillRepository repository =
                new FileSystemSkillRepository(baseDir, true, "source", false, false);

        assertEquals(
                List.of("A description here.", "B description here."),
                repository.getAllSkills().stream().map(AgentSkill::getDescription).toList());
        assertEquals("B description here.", repository.getSkill("demo").getDescription());
        assertEquals(
                "B description here.",
                SkillFileSystemHelper.loadSkill(baseDir, "demo", "source", false, false, 5)
                        .getDescription());

        AgentSkill updated =
                repository.getSkill("demo").toBuilder().skillContent("B updated").build();
        assertTrue(repository.save(List.of(updated), true));
        assertTrue(Files.readString(last.resolve("SKILL.md")).contains("B updated"));
        assertFalse(Files.readString(first.resolve("SKILL.md")).contains("B updated"));

        assertTrue(repository.delete("demo"));
        assertFalse(Files.exists(last));
        assertTrue(Files.exists(first.resolve("SKILL.md")));
        assertEquals("A description here.", repository.getSkill("demo").getDescription());
    }

    @Test
    void helperOverloadsUseTheSameRecursiveDirectorySet() throws IOException {
        writeSkillAt(baseDir.resolve("category/helper"), "helper", "helper body");

        assertEquals(List.of("helper"), SkillFileSystemHelper.getAllSkillNames(baseDir, true, 5));
        List<AgentSkill> skills =
                SkillFileSystemHelper.getAllSkills(baseDir, "test", false, true, 5);
        assertEquals(1, skills.size());
        assertEquals("helper", skills.get(0).getName());
        assertTrue(skills.get(0).getResources().isEmpty());
        assertEquals(
                "helper",
                SkillFileSystemHelper.loadSkill(baseDir, "helper", "test", false, true, 5)
                        .getName());
        assertTrue(SkillFileSystemHelper.skillExists(baseDir, "helper", true, 5));
    }

    private FileSystemSkillRepository recursiveRepository(int maxScanDepth) {
        return new FileSystemSkillRepository(baseDir, true, null, false, true, maxScanDepth);
    }

    private static List<String> skillNames(List<AgentSkill> skills) {
        return skills.stream().map(AgentSkill::getName).toList();
    }

    private static Path writeSkillAt(Path dir, String name, String body) throws IOException {
        return writeSkillAt(dir, name, name + " description", body);
    }

    private static Path writeSkillAt(Path dir, String name, String description, String body)
            throws IOException {
        Files.createDirectories(dir);
        String markdown =
                "---\n"
                        + "name: "
                        + name
                        + "\n"
                        + "description: "
                        + description
                        + "\n"
                        + "---\n"
                        + body;
        Files.writeString(dir.resolve("SKILL.md"), markdown, StandardCharsets.UTF_8);
        return dir;
    }
}
