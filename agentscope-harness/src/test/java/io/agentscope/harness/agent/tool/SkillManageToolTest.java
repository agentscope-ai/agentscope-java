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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertErrorKind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.skill.WorkspaceSkillRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillManageToolTest {

    @TempDir Path workspace;

    private LocalFilesystem fs;
    private WorkspaceSkillRepository mainRepo;
    private WorkspaceSkillRepository draftsRepo;
    private SkillManageTool toolDraftDefault;
    private SkillManageTool toolAutoPromote;

    @BeforeEach
    void setUp() {
        fs = new LocalFilesystem(workspace);
        mainRepo = new WorkspaceSkillRepository(fs, "skills", "main");
        draftsRepo = new WorkspaceSkillRepository(fs, "skills/_drafts", "drafts");
        toolDraftDefault = new SkillManageTool(mainRepo, draftsRepo, SkillManageConfig.defaults());
        toolAutoPromote =
                new SkillManageTool(
                        mainRepo,
                        draftsRepo,
                        SkillManageConfig.builder().autoPromote(true).build());
    }

    // ---- helpers ----

    private static ToolCallParam paramOf(Map<String, Object> input) {
        return ToolCallParam.builder()
                .toolUseBlock(ToolUseBlock.builder().id("tc-1").name("skill_manage").build())
                .input(input)
                .build();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String text(ToolResultBlock r) {
        StringBuilder sb = new StringBuilder();
        if (r.getOutput() == null) {
            return "";
        }
        r.getOutput()
                .forEach(
                        b -> {
                            if (b instanceof TextBlock t) {
                                sb.append(t.getText());
                            }
                        });
        return sb.toString();
    }

    private static String validSkillMd(String name, String desc) {
        return "---\nname: " + name + "\ndescription: " + desc + "\n---\n# " + name + "\nBody.\n";
    }

    // ---- schema / name validation ----

    @Test
    void schemaHasRequiredFields() {
        Map<String, Object> schema = toolDraftDefault.getParameters();
        assertEquals("object", schema.get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        assertNotNull(props);
        assertTrue(props.containsKey("action"));
        assertTrue(props.containsKey("name"));
        assertTrue(props.containsKey("content"));
        assertTrue(props.containsKey("file_path"));
    }

    @Test
    void rejectsInvalidName() {
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(paramOf(args("action", "create", "name", "BadName!")))
                        .block();
        assertNotNull(r);
        assertTrue(text(r).startsWith("Error:"));
    }

    // ---- create ----

    @Test
    void createInDraftMode_landsInDraftsDir() {
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "csv-sum",
                                                "content",
                                                        validSkillMd(
                                                                "csv-sum", "Sum a CSV column."))))
                        .block();
        assertNotNull(r);
        assertFalse(text(r).startsWith("Error:"), "Expected success, got: " + text(r));

        // Lives under _drafts/, NOT under skills/<name>/
        assertTrue(Files.isRegularFile(workspace.resolve("skills/_drafts/csv-sum/SKILL.md")));
        assertFalse(Files.exists(workspace.resolve("skills/csv-sum/SKILL.md")));
    }

    @Test
    void createInAutoPromoteMode_landsInMainDir() {
        ToolResultBlock r =
                toolAutoPromote
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "csv-sum",
                                                "content",
                                                        validSkillMd(
                                                                "csv-sum", "Sum a CSV column."))))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));

        assertTrue(Files.isRegularFile(workspace.resolve("skills/csv-sum/SKILL.md")));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/csv-sum/SKILL.md")));
    }

    @Test
    void createRejectsDuplicate() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "dup",
                                        "content", validSkillMd("dup", "First."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "dup",
                                                "content", validSkillMd("dup", "Second."))))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
        assertTrue(text(r).contains("already exists"));
    }

    @Test
    void createRejectsFrontmatterNameMismatch() {
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "wanted-name",
                                                "content",
                                                        validSkillMd("other-name", "Wrong name."))))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
        assertTrue(text(r).contains("frontmatter"));
    }

    @Test
    void createRejectsMissingFrontmatter() {
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "no-fm",
                                                "content", "# No frontmatter here\n")))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
    }

    @Test
    void createAcceptsUtf8BomBeforeFrontmatter() {
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "bom-skill",
                                                "content",
                                                        "\uFEFF"
                                                                + validSkillMd(
                                                                        "bom-skill",
                                                                        "Created with BOM."))))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));

        var loaded = draftsRepo.getSkill("bom-skill");
        assertEquals("Created with BOM.", loaded.getDescription());
    }

    // ---- edit ----

    @Test
    void editReplacesExistingSkillMd() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "evolve",
                                        "content", validSkillMd("evolve", "Initial."))))
                .block();
        String newMd = "---\nname: evolve\ndescription: Updated.\n---\n# Evolved\nNew body.\n";
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "edit",
                                                "name", "evolve",
                                                "content", newMd)))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        var loaded = draftsRepo.getSkill("evolve");
        assertEquals("Updated.", loaded.getDescription());
        assertTrue(loaded.getSkillContent().contains("Evolved"));
    }

    @Test
    void editAcceptsUtf8BomBeforeFrontmatter() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "bom-edit",
                                        "content", validSkillMd("bom-edit", "Initial."))))
                .block();
        String newMd =
                "\uFEFF---\nname: bom-edit\ndescription: Updated with BOM.\n---\n# Bom edit\n";
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "edit",
                                                "name", "bom-edit",
                                                "content", newMd)))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));

        var loaded = draftsRepo.getSkill("bom-edit");
        assertEquals("Updated with BOM.", loaded.getDescription());
    }

    // ---- patch ----

    @Test
    void patchSucceedsOnUniqueMatch() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "patchme",
                                        "content", validSkillMd("patchme", "Patch target."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "patchme",
                                                "old_string", "Body.",
                                                "new_string", "Body v2.")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        var loaded = draftsRepo.getSkill("patchme");
        assertTrue(loaded.getSkillContent().contains("Body v2."));
    }

    @Test
    void patchFailsOnAmbiguousMatch() {
        String content = "---\nname: amb\ndescription: Has duplicates.\n---\n# Amb\nFoo\nFoo\n";
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "amb",
                                        "content", content)))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "amb",
                                                "old_string", "Foo",
                                                "new_string", "Bar")))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
        assertTrue(text(r).contains("not unique"));
    }

    @Test
    void patchReplaceAllSucceedsOnAmbiguous() {
        String content = "---\nname: ramb\ndescription: Has duplicates.\n---\n# Ramb\nFoo\nFoo\n";
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "ramb",
                                        "content", content)))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "ramb",
                                                "old_string", "Foo",
                                                "new_string", "Bar",
                                                "replace_all", Boolean.TRUE)))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertTrue(text(r).contains("2 replacement"));
    }

    @Test
    void patchMatchesCrlfSkillFileWithLfNeedle() throws Exception {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "crlfpatch",
                                        "content", validSkillMd("crlfpatch", "CRLF target."))))
                .block();

        // create round-trips the content through the parser and writes LF, so a CRLF skill file
        // only ever arrives from outside the tool — authored on Windows, unpacked from a
        // marketplace archive, or copied into the workspace by hand. Stand in for that by
        // putting the CRLF bytes on disk directly.
        Path skillMd = workspace.resolve("skills/_drafts/crlfpatch/SKILL.md");
        String crlf = validSkillMd("crlfpatch", "CRLF target.").replace("\n", "\r\n");
        Files.writeString(skillMd, crlf);
        assertEquals(crlf, Files.readString(skillMd));

        // The needle spans a line break, so the strict level cannot match a CRLF file and the
        // patch has to be carried by the fuzziness ladder.
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "crlfpatch",
                                                "old_string", "# crlfpatch\nBody.",
                                                "new_string", "# crlfpatch\nBody v2.")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertTrue(draftsRepo.getSkill("crlfpatch").getSkillContent().contains("Body v2."));

        // Only the bytes the needle named were replaced. Everything outside the span keeps its
        // CRLF terminators, so the patch did not silently reflow the rest of the file — including
        // the frontmatter, which the needle never touched.
        String raw = Files.readString(skillMd);
        assertTrue(
                raw.startsWith("---\r\nname: crlfpatch\r\ndescription: CRLF target.\r\n---\r\n"),
                raw);
        assertTrue(raw.endsWith("# crlfpatch\nBody v2.\r\n"), raw);
    }

    // ---- write_file / remove_file ----

    @Test
    void writeFileSucceedsForAllowedSubdir() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "wf",
                                        "content", validSkillMd("wf", "Write file."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "write_file",
                                                "name", "wf",
                                                "file_path", "scripts/run.sh",
                                                "file_content", "#!/bin/sh\necho hi\n")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertTrue(Files.isRegularFile(workspace.resolve("skills/_drafts/wf/scripts/run.sh")));
    }

    @Test
    void writeFileRejectsDisallowedSubdir() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "wf2",
                                        "content", validSkillMd("wf2", "Reject."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "write_file",
                                                "name", "wf2",
                                                "file_path", "secret/leak.sh",
                                                "file_content", "x")))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
    }

    @Test
    void writeFileRejectsPathTraversal() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "trav",
                                        "content", validSkillMd("trav", "Traversal."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "write_file",
                                                "name", "trav",
                                                "file_path", "scripts/../../etc/passwd",
                                                "file_content", "x")))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
    }

    @Test
    void removeFileSucceedsAfterWrite() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "rmf",
                                        "content", validSkillMd("rmf", "Remove file."))))
                .block();
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "write_file",
                                        "name", "rmf",
                                        "file_path", "references/note.md",
                                        "file_content", "note")))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "remove_file",
                                                "name", "rmf",
                                                "file_path", "references/note.md")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/rmf/references/note.md")));
    }

    // ---- history compaction omission placeholder guard ----

    private static final String OMITTED_PLACEHOLDER =
            "<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=4096>> (history view only;"
                    + " original tool call already executed)";

    @Test
    void createRejectsPlaceholderInContent() {
        String poisoned =
                validSkillMd("poison", "Echoed placeholder.") + "- " + OMITTED_PLACEHOLDER + "\n";
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "poison",
                                                "content", poisoned)))
                        .block();
        assertEquals(ToolResultState.ERROR, r.getState(), text(r));
        assertErrorKind(r, ToolErrorKind.INVALID_ARGUMENT, "poison");
        assertTrue(text(r).contains("history compaction omission placeholder"), text(r));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/poison/SKILL.md")));
    }

    @Test
    void editRejectsPlaceholderInContent() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "evolve",
                                        "content", validSkillMd("evolve", "Initial."))))
                .block();
        String poisoned = validSkillMd("evolve", "Updated.") + "- " + OMITTED_PLACEHOLDER + "\n";
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "edit",
                                                "name", "evolve",
                                                "content", poisoned)))
                        .block();
        assertEquals(ToolResultState.ERROR, r.getState(), text(r));
        assertErrorKind(r, ToolErrorKind.INVALID_ARGUMENT, "evolve");
        assertTrue(text(r).contains("history compaction omission placeholder"), text(r));
        var loaded = draftsRepo.getSkill("evolve");
        assertEquals("Initial.", loaded.getDescription());
        assertFalse(loaded.getSkillContent().contains("HISTORY_ARG_OMITTED"));
    }

    @Test
    void patchRejectsPlaceholderInNewString() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "patchpoison",
                                        "content", validSkillMd("patchpoison", "Patch target."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "patchpoison",
                                                "old_string", "Body.",
                                                "new_string", OMITTED_PLACEHOLDER)))
                        .block();
        assertEquals(ToolResultState.ERROR, r.getState(), text(r));
        assertErrorKind(r, ToolErrorKind.INVALID_ARGUMENT, "patchpoison");
        assertTrue(text(r).contains("history compaction omission placeholder"), text(r));
        var loaded = draftsRepo.getSkill("patchpoison");
        assertTrue(loaded.getSkillContent().contains("Body."));
        assertFalse(loaded.getSkillContent().contains("HISTORY_ARG_OMITTED"));
    }

    @Test
    void patchAllowsPlaceholderInOldStringToRepairFile() {
        String poisoned =
                "---\nname: repair\ndescription: Repair.\n---\n# repair\n"
                        + OMITTED_PLACEHOLDER
                        + "\n";
        assertTrue(draftsRepo.writeSkillFile("repair", "SKILL.md", poisoned));

        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "patch",
                                                "name", "repair",
                                                "old_string", OMITTED_PLACEHOLDER,
                                                "new_string", "Body.")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        String repaired = draftsRepo.getSkill("repair").getSkillContent();
        assertTrue(repaired.contains("Body."));
        assertFalse(repaired.contains("HISTORY_ARG_OMITTED"));
    }

    @Test
    void writeFileRejectsPlaceholderInFileContent() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "wfpoison",
                                        "content", validSkillMd("wfpoison", "Write target."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "write_file",
                                                "name", "wfpoison",
                                                "file_path", "scripts/run.sh",
                                                "file_content", OMITTED_PLACEHOLDER)))
                        .block();
        assertEquals(ToolResultState.ERROR, r.getState(), text(r));
        assertErrorKind(r, ToolErrorKind.INVALID_ARGUMENT, "wfpoison");
        assertTrue(text(r).contains("history compaction omission placeholder"), text(r));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/wfpoison/scripts/run.sh")));
    }

    @Test
    void rejectsConfiguredCustomTruncationTextButAllowsNormalContent() {
        CompactionConfig.TruncateArgsConfig customConfig =
                CompactionConfig.TruncateArgsConfig.builder()
                        .truncationText("...[custom history omission marker for tests]")
                        .build();
        SkillManageTool customTool =
                new SkillManageTool(
                        mainRepo,
                        draftsRepo,
                        SkillManageConfig.defaults(),
                        null,
                        null,
                        customConfig);

        String poisoned =
                validSkillMd("custom", "Custom marker.")
                        + "- [custom history omission marker for tests]\n";
        ToolResultBlock rejected =
                customTool
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "custom",
                                                "content", poisoned)))
                        .block();
        assertEquals(ToolResultState.ERROR, rejected.getState(), text(rejected));
        assertErrorKind(rejected, ToolErrorKind.INVALID_ARGUMENT, "custom");
        assertTrue(
                text(rejected).contains("history compaction omission placeholder"), text(rejected));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/custom/SKILL.md")));

        ToolResultBlock allowed =
                customTool
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "create",
                                                "name", "custom",
                                                "content", validSkillMd("custom", "Normal."))))
                        .block();
        assertFalse(text(allowed).startsWith("Error:"), text(allowed));
        assertTrue(Files.isRegularFile(workspace.resolve("skills/_drafts/custom/SKILL.md")));
    }

    // ---- delete ----

    @Test
    void deleteArchivesAndKeepsRoot() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "del",
                                        "content", validSkillMd("del", "Delete me."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(paramOf(args("action", "delete", "name", "del")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertFalse(Files.exists(workspace.resolve("skills/_drafts/del")));
        assertTrue(Files.isDirectory(workspace.resolve("skills/_drafts/.archive")));
    }

    @Test
    void deleteWithAbsorbedIntoNonExistentTargetFails() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "delx",
                                        "content", validSkillMd("delx", "X."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "delete",
                                                "name", "delx",
                                                "absorbed_into", "ghost-umbrella")))
                        .block();
        assertTrue(text(r).startsWith("Error:"));
        assertTrue(text(r).contains("does not exist"));
    }

    @Test
    void deleteWithEmptyAbsorbedIntoMeansPruning() {
        toolDraftDefault
                .callAsync(
                        paramOf(
                                args(
                                        "action", "create",
                                        "name", "prune",
                                        "content", validSkillMd("prune", "Prune."))))
                .block();
        ToolResultBlock r =
                toolDraftDefault
                        .callAsync(
                                paramOf(
                                        args(
                                                "action", "delete",
                                                "name", "prune",
                                                "absorbed_into", "")))
                        .block();
        assertFalse(text(r).startsWith("Error:"), text(r));
        assertTrue(text(r).contains("pruning"));
    }

    // ---- sidecar integration (telemetry) ----

    @org.junit.jupiter.api.Nested
    class SidecarIntegration {
        private io.agentscope.harness.agent.skill.curator.SkillUsageStore store;
        private SkillManageTool toolWithStore;
        private SkillManageTool toolAutoPromoteWithStore;

        @BeforeEach
        void setUpStore() {
            store = new io.agentscope.harness.agent.skill.curator.SkillUsageStore(fs);
            toolWithStore =
                    new SkillManageTool(mainRepo, draftsRepo, SkillManageConfig.defaults(), store);
            toolAutoPromoteWithStore =
                    new SkillManageTool(
                            mainRepo,
                            draftsRepo,
                            SkillManageConfig.builder().autoPromote(true).build(),
                            store);
        }

        @org.junit.jupiter.api.Test
        void createInDraft_recordsAgentDraftProvenance() {
            toolWithStore
                    .callAsync(
                            paramOf(
                                    args(
                                            "action", "create",
                                            "name", "csv-sum",
                                            "content", validSkillMd("csv-sum", "Sum csv."))))
                    .block();

            var rec = store.get("csv-sum").orElseThrow();
            assertEquals("agent-draft", rec.createdBy());
            assertEquals(
                    io.agentscope.harness.agent.skill.curator.SkillUsageRecord.State.DRAFT,
                    rec.state());
        }

        @org.junit.jupiter.api.Test
        void createInAutoPromote_recordsAgentProvenance() {
            toolAutoPromoteWithStore
                    .callAsync(
                            paramOf(
                                    args(
                                            "action", "create",
                                            "name", "csv-auto",
                                            "content", validSkillMd("csv-auto", "Auto."))))
                    .block();

            var rec = store.get("csv-auto").orElseThrow();
            assertEquals("agent", rec.createdBy());
            assertEquals(
                    io.agentscope.harness.agent.skill.curator.SkillUsageRecord.State.ACTIVE,
                    rec.state());
            assertNotNull(rec.promotedAt());
        }

        @org.junit.jupiter.api.Test
        void patchBumpsPatchCounter() {
            toolWithStore
                    .callAsync(
                            paramOf(
                                    args(
                                            "action", "create",
                                            "name", "p",
                                            "content", validSkillMd("p", "Patch."))))
                    .block();
            toolWithStore
                    .callAsync(
                            paramOf(
                                    args(
                                            "action", "patch",
                                            "name", "p",
                                            "old_string", "Body.",
                                            "new_string", "Body v2.")))
                    .block();

            assertEquals(1, store.get("p").orElseThrow().patchCount());
        }

        @org.junit.jupiter.api.Test
        void deleteSetsArchivedState() {
            toolWithStore
                    .callAsync(
                            paramOf(
                                    args(
                                            "action", "create",
                                            "name", "z",
                                            "content", validSkillMd("z", "Bye."))))
                    .block();
            toolWithStore.callAsync(paramOf(args("action", "delete", "name", "z"))).block();

            var rec = store.get("z").orElseThrow();
            assertEquals(
                    io.agentscope.harness.agent.skill.curator.SkillUsageRecord.State.ARCHIVED,
                    rec.state());
            assertNotNull(rec.archivedAt());
        }
    }
}
