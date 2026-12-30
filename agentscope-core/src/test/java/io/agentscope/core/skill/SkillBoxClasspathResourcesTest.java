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
package io.agentscope.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("unit")
class SkillBoxClasspathResourcesTest {

    @TempDir Path workDir;

    @ParameterizedTest
    @ValueSource(strings = {"classpath:skills/demo", "classpath:skills*", "custom.", "custom.."})
    void uploadsSiblingResourcesAndAdvertisesTheirActualDirectory(String source)
            throws IOException {
        SkillBox box = box();
        AgentSkill skill = skill(source, "resource content");
        box.registerSkill(skill);

        box.uploadSkillFiles();

        List<Path> resources = resources();
        assertEquals(1, resources.size());
        Path directory = resources.get(0).getParent();
        assertEquals(box.getUploadDir(), directory.getParent());
        assertFalse(directory.getFileName().toString().endsWith("."));
        assertTrue(directory.getFileName().toString().matches("[A-Za-z0-9_.-]+"));
        assertEquals("resource content", Files.readString(resources.get(0)));
        assertEquals("print('hello')", Files.readString(directory.resolve("scripts/run.py")));
        assertSame(skill, box.getSkill(skill.getSkillId()));
        String prompt = box.getSkillPrompt();
        assertTrue(prompt.contains("<skill-id>" + skill.getSkillId() + "</skill-id>"));
        assertTrue(prompt.contains("<files-root>" + directory + "</files-root>"));
        assertFalse(prompt.contains("/<skill-id>/scripts/"));
    }

    @Test
    void keepsSameNamedSkillsFromDifferentSourcesSeparate() throws IOException {
        SkillBox box = box();
        box.registerSkill(skill("classpath:skills/demo", "first"));
        box.registerSkill(skill("classpath_skills/demo", "second"));

        box.uploadSkillFiles();

        List<Path> resources = resources();
        assertEquals(2, resources.size());
        assertEquals(
                List.of("first", "second"), resources.stream().map(this::read).sorted().toList());
        String prompt = box.getSkillPrompt();
        for (Path resource : resources) {
            assertTrue(prompt.contains("<files-root>" + resource.getParent() + "</files-root>"));
        }
    }

    @Test
    void preservesTheDirectoryOfSimpleExistingSkillIds() throws IOException {
        SkillBox box = box();
        box.registerSkill(skill("custom", "resource content"));

        box.uploadSkillFiles();

        assertEquals(
                "resource content",
                Files.readString(workDir.resolve("skills/demo_custom/SOUL.md")));
    }

    @Test
    void derivedDirectoriesCannotAliasExistingPortableSkillIds() throws IOException {
        SkillBox box = box();
        box.registerSkill(skill("classpath:skills/demo", "derived"));
        // SHA-256 of demo_classpath:skills/demo is itself a valid unencoded source identifier.
        box.registerSkill(
                skill(
                        "52e7cae28846fb96aac600ab137cb41ec2e399f745e02e73a051fc8aed923a0a",
                        "portable"));

        box.uploadSkillFiles();

        List<Path> resources = resources();
        assertEquals(2, resources.size());
        assertEquals(
                List.of("derived", "portable"),
                resources.stream().map(this::read).sorted().toList());
    }

    @Test
    void boundsTheDirectoryNameForLongSourceIdentifiers() throws IOException {
        SkillBox box = box();
        box.registerSkill(skill("a".repeat(300), "resource content"));

        box.uploadSkillFiles();

        List<Path> resources = resources();
        assertEquals(1, resources.size());
        assertTrue(resources.get(0).getParent().getFileName().toString().length() <= 255);
        assertEquals("resource content", Files.readString(resources.get(0)));
    }

    private SkillBox box() {
        SkillBox box = new SkillBox(new Toolkit());
        box.setWorkDir(workDir);
        box.getSkillPromptProvider().setCodeExecutionEnable(true);
        return box;
    }

    private AgentSkill skill(String source, String content) {
        return new AgentSkill(
                "demo",
                "Demo skill",
                "# Instructions",
                Map.of("SOUL.md", content, "scripts/run.py", "print('hello')"),
                source);
    }

    private List<Path> resources() throws IOException {
        try (Stream<Path> walk = Files.walk(workDir)) {
            return walk.filter(path -> path.endsWith("SOUL.md")).toList();
        }
    }

    private String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
