/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentSkillPromptProviderTest {

    private SkillRegistry skillRegistry;
    private AgentSkillPromptProvider provider;

    @BeforeEach
    void setUp() {
        skillRegistry = new SkillRegistry();
        provider = new AgentSkillPromptProvider(skillRegistry);
    }

    @Test
    @DisplayName("Should return empty string when no skills registered")
    void testNoSkillsReturnsEmpty() {
        String prompt = provider.getSkillSystemPrompt();

        assertEquals("", prompt);
    }

    @Test
    @DisplayName("Should render metadata as XML for single skill")
    void testSingleSkill() {
        AgentSkill skill =
                new AgentSkill("test-skill", "Test Skill Description", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("## Available Skills"));
        assertTrue(prompt.contains("<available_skills>"));
        assertTrue(prompt.contains("<skill>"));
        assertTrue(prompt.contains("<name>test-skill</name>"));
        assertTrue(prompt.contains("<description>Test Skill Description</description>"));
        assertTrue(prompt.contains("<skill-id>test-skill_custom</skill-id>"));
        assertTrue(prompt.contains("</skill>"));
        assertTrue(prompt.contains("</available_skills>"));
    }

    @Test
    @DisplayName("Should preserve metadata order in XML output")
    void testMetadataOrder() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "trello");
        metadata.put("description", "Manage Trello boards");
        metadata.put("homepage", "https://developer.atlassian.com/cloud/trello/rest/");
        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("trello_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        int nameIndex = prompt.indexOf("<name>trello</name>");
        int descriptionIndex = prompt.indexOf("<description>Manage Trello boards</description>");
        int homepageIndex =
                prompt.indexOf(
                        "<homepage>https://developer.atlassian.com/cloud/trello/rest/</homepage>");
        int skillIdIndex = prompt.indexOf("<skill-id>trello_custom</skill-id>");

        assertTrue(nameIndex < descriptionIndex);
        assertTrue(descriptionIndex < homepageIndex);
        assertTrue(homepageIndex < skillIdIndex);
    }

    @Test
    @DisplayName("Should render nested metadata as nested XML")
    void testNestedMetadataXml() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "trello");
        metadata.put("description", "Manage Trello boards");
        metadata.put(
                "metadata",
                Map.of(
                        "clawdbot",
                        Map.of(
                                "emoji",
                                "📋",
                                "requires",
                                Map.of(
                                        "bins", List.of("jq"),
                                        "env", List.of("TRELLO_API_KEY", "TRELLO_TOKEN")))));

        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("trello_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("<metadata>"));
        assertTrue(prompt.contains("<clawdbot>"));
        assertTrue(prompt.contains("<emoji>📋</emoji>"));
        assertTrue(prompt.contains("<requires>"));
        assertTrue(prompt.contains("<bins>"));
        assertTrue(prompt.contains("<item>jq</item>"));
        assertTrue(prompt.contains("<env>"));
        assertTrue(prompt.contains("<item>TRELLO_API_KEY</item>"));
        assertTrue(prompt.contains("<item>TRELLO_TOKEN</item>"));
    }

    @Test
    @DisplayName("Should expose only name and description when all metadata is disabled")
    void testExposeOnlyCoreMetadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "trello");
        metadata.put("description", "Manage Trello boards");
        metadata.put("homepage", "https://developer.atlassian.com/cloud/trello/rest/");
        metadata.put("metadata", Map.of("clawdbot", Map.of("emoji", "📋")));
        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("trello_custom", skill);

        provider.setExposeAllMetadata(false);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("<name>trello</name>"));
        assertTrue(prompt.contains("<description>Manage Trello boards</description>"));
        assertTrue(prompt.contains("<skill-id>trello_custom</skill-id>"));
        assertFalse(prompt.contains("<homepage>"));
        assertFalse(prompt.contains("<metadata>"));
    }

    @Test
    @DisplayName("Should omit null metadata values from XML output")
    void testOmitNullMetadataValues() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "trello");
        metadata.put("description", "Manage Trello boards");
        metadata.put("homepage", null);
        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("trello_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertFalse(prompt.contains("<homepage>null</homepage>"));
        assertFalse(prompt.contains("<homepage></homepage>"));
        assertFalse(prompt.contains("<homepage>"));
    }

    @Test
    @DisplayName("Should escape special characters in XML")
    void testXmlEscaping() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "test-skill");
        metadata.put("description", "Description with <xml> & \"quotes\" and 'apostrophes'");
        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(
                prompt.contains(
                        "<description>Description with &lt;xml&gt; &amp; &quot;quotes&quot; and"
                                + " &apos;apostrophes&apos;</description>"));
    }

    @Test
    @DisplayName("Should fallback to entry tag for invalid metadata keys")
    void testInvalidMetadataKeyFallback() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", "test-skill");
        metadata.put("description", "desc");
        metadata.put("tool:config", "enabled");
        AgentSkill skill = new AgentSkill(metadata, "# Content", null, null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("<entry key=\"tool:config\">enabled</entry>"));
    }

    @Test
    @DisplayName("Should not include code execution section when not enabled")
    void testNoCodeExecutionSectionByDefault() {
        AgentSkill skill = new AgentSkill("test-skill", "Test Skill", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        String prompt = provider.getSkillSystemPrompt();

        assertFalse(prompt.contains("## Code Execution"));
        assertFalse(prompt.contains("<code_execution>"));
    }

    @Test
    @DisplayName("Should not include code execution section when enabled but uploadDir not set")
    void testNoCodeExecutionSectionWhenEnabledButNoUploadDir() {
        AgentSkill skill = new AgentSkill("test-skill", "Test Skill", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        provider.setCodeExecutionEnable(true);

        String prompt = provider.getSkillSystemPrompt();

        assertFalse(prompt.contains("## Code Execution"));
        assertFalse(prompt.contains("<code_execution>"));
    }

    @Test
    @DisplayName("Should include code execution section with uploadDir when enabled")
    void testCodeExecutionSectionIncludedWhenEnabled(@TempDir Path tempDir) {
        AgentSkill skill = new AgentSkill("test-skill", "Test Skill", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        provider.setCodeExecutionEnable(true);
        provider.setUploadDir(tempDir);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("## Code Execution"));
        assertTrue(prompt.contains("<code_execution>"));
        assertTrue(prompt.contains("</code_execution>"));
        assertTrue(prompt.contains(tempDir.toAbsolutePath().toString()));
    }

    @Test
    @DisplayName("Code execution section should appear after </available_skills>")
    void testCodeExecutionSectionAppearsAfterAvailableSkills(@TempDir Path tempDir) {
        AgentSkill skill = new AgentSkill("test-skill", "Test Skill", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        provider.setCodeExecutionEnable(true);
        provider.setUploadDir(tempDir);

        String prompt = provider.getSkillSystemPrompt();

        int availableSkillsEnd = prompt.indexOf("</available_skills>");
        int codeExecutionStart = prompt.indexOf("## Code Execution");
        assertTrue(availableSkillsEnd < codeExecutionStart);
    }

    @Test
    @DisplayName("Should use custom code execution instruction when set")
    void testCustomCodeExecutionInstruction(@TempDir Path tempDir) {
        AgentSkill skill = new AgentSkill("test-skill", "Test Skill", "# Content", null);
        skillRegistry.registerSkill("test-skill_custom", skill);

        provider.setCodeExecutionEnable(true);
        provider.setUploadDir(tempDir);
        provider.setCodeExecutionInstruction("## Custom Section\nSkills dir: %s");

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("## Custom Section"));
        assertTrue(prompt.contains("Skills dir: " + tempDir.toAbsolutePath()));
        assertFalse(prompt.contains("## Code Execution"));
    }

    // ===================== Path-B additions: per-skill <files-root> =====================

    @Test
    @DisplayName("Should emit per-skill <files-root> when codeExecution on and skill has originDir")
    void testEmitsPerSkillFilesRoot(@TempDir Path tempDir) {
        Path origin = tempDir.resolve("alpha").toAbsolutePath().normalize();
        AgentSkill skill =
                AgentSkill.builder()
                        .name("alpha")
                        .description("alpha skill")
                        .skillContent("# Content")
                        .originDir(origin)
                        .build();
        skillRegistry.registerSkill("alpha_custom", skill);

        provider.setCodeExecutionEnable(true);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("<files-root>" + origin + "</files-root>"));
        // No uploadDir set, all skills have originDir => uses per-skill template (no %s
        // substitution needed; uses DEFAULT_PER_SKILL_CODE_EXECUTION_INSTRUCTION).
        assertTrue(prompt.contains("Each skill in <available_skills>"));
    }

    @Test
    @DisplayName("Should NOT emit <files-root> when codeExecution is off")
    void testNoFilesRootWhenCodeExecutionOff(@TempDir Path tempDir) {
        Path origin = tempDir.resolve("alpha").toAbsolutePath().normalize();
        AgentSkill skill =
                AgentSkill.builder()
                        .name("alpha")
                        .description("alpha skill")
                        .skillContent("# Content")
                        .originDir(origin)
                        .build();
        skillRegistry.registerSkill("alpha_custom", skill);

        // codeExecutionEnabled defaults to false
        String prompt = provider.getSkillSystemPrompt();

        assertFalse(prompt.contains("<files-root>"));
        assertFalse(prompt.contains("## Code Execution"));
    }

    @Test
    @DisplayName("Should expose both original and materialized skill directories")
    void testMixedOriginsUsePerSkillFilesRoot(@TempDir Path tempDir) {
        Path origin = tempDir.resolve("alpha").toAbsolutePath().normalize();
        AgentSkill withOrigin =
                AgentSkill.builder()
                        .name("alpha")
                        .description("alpha skill")
                        .skillContent("# A")
                        .originDir(origin)
                        .build();
        AgentSkill noOrigin = new AgentSkill("beta", "beta skill", "# B", null); // no originDir
        skillRegistry.registerSkill("alpha_custom", withOrigin);
        skillRegistry.registerSkill("beta_custom", noOrigin);

        provider.setCodeExecutionEnable(true);
        provider.setUploadDir(tempDir);

        String prompt = provider.getSkillSystemPrompt();

        assertTrue(prompt.contains("Each skill in <available_skills>"));
        assertTrue(prompt.contains("<files-root>" + origin + "</files-root>"));
        assertTrue(
                prompt.contains(
                        "<files-root>"
                                + tempDir.resolve("beta_custom").toAbsolutePath()
                                + "</files-root>"));
        assertFalse(prompt.contains("/<skill-id>/scripts/"));
    }

    @Test
    @DisplayName("Should match SkillFilter against skill name instead of composite skill id")
    void testBareNameFilterMatchesSkillWithCompositeId() {
        AgentSkill visible =
                new AgentSkill(
                        "host-forensics-client",
                        "visible",
                        "# Content",
                        null,
                        "filesystem-agentscope_skills");
        AgentSkill hidden =
                new AgentSkill(
                        "other-skill", "hidden", "# Content", null, "filesystem-agentscope_skills");
        skillRegistry.registerSkill(visible.getSkillId(), visible);
        skillRegistry.registerSkill(hidden.getSkillId(), hidden);

        // User passes bare skill name (the natural API usage)
        String prompt = provider.getSkillSystemPrompt(SkillFilter.only("host-forensics-client"));

        assertTrue(
                prompt.contains(
                        "<skill-id>host-forensics-client_filesystem-agentscope_skills</skill-id>"));
        assertFalse(
                prompt.contains("<skill-id>other-skill_filesystem-agentscope_skills</skill-id>"));
    }

    @Test
    @DisplayName("Should hide skill disabled by name")
    void testFilterDisableByNameHidesSkill() {
        AgentSkill visible = new AgentSkill("visible", "visible", "# Content", null);
        AgentSkill hidden = new AgentSkill("hidden", "hidden", "# Content", null);
        skillRegistry.registerSkill(visible.getSkillId(), visible);
        skillRegistry.registerSkill(hidden.getSkillId(), hidden);

        String prompt =
                provider.getSkillSystemPrompt(
                        SkillFilter.all().overlay(SkillFilter.disable("hidden")));

        assertTrue(prompt.contains("<skill-id>visible_custom</skill-id>"));
        assertFalse(prompt.contains("<skill-id>hidden_custom</skill-id>"));
    }

    @Test
    @DisplayName("Should not match SkillFilter against composite skill id")
    void testFilterDoesNotMatchCompositeId() {
        AgentSkill visible = new AgentSkill("visible", "visible", "# Content", null);
        skillRegistry.registerSkill(visible.getSkillId(), visible);

        String prompt = provider.getSkillSystemPrompt(SkillFilter.only("visible_custom"));

        assertFalse(prompt.contains("<skill-id>visible_custom</skill-id>"));
    }
}
