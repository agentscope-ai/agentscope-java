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
package io.agentscope.harness.agent.skill.runtime;

import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.util.MarkdownSkillParser;
import io.agentscope.core.skill.util.SkillFileSystemHelper;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.skill.SkillResources;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * The harness-native {@code load_skill_through_path} {@link AgentTool}.
 *
 * <p>Query order for any {@code path} other than {@code SKILL.md}:
 *
 * <ol>
 *   <li>{@code skill.getResources().get(path)} — in-memory map (Layer 1/3 host repositories and
 *       marketplace repositories that preload everything)
 *   <li>{@code entry.lazyResources().read(path)} — filesystem fallback. Populated by sources
 *       that implement {@link io.agentscope.harness.agent.skill.LazyResourceCapable} (e.g.
 *       {@code WorkspaceSkillRepository}) or, for other repositories, by an origin-dir reader
 *       built from {@code skill.getOriginDir()} when present
 *   <li>Not found → error with a deduped enumeration of {@code SKILL.md} + in-memory keys +
 *       lazy listing
 * </ol>
 *
 * <p>The registered tool resolves the filtered catalog from each {@link
 * ToolCallParam#getRuntimeContext() tool call's RuntimeContext}, keeping concurrent calls and
 * sessions isolated without re-registering the tool. A legacy catalog reference is consulted only
 * for deprecated callers that invoke the tool without any RuntimeContext.
 */
@SuppressWarnings("deprecation")
public final class SkillLoadTool implements AgentTool {

    public static final String TOOL_NAME = "load_skill_through_path";
    private static final String SKILL_FILE = "SKILL.md";

    private static final Logger log = LoggerFactory.getLogger(SkillLoadTool.class);

    private final AtomicReference<SkillCatalog> legacyCatalogRef;
    private final boolean exposeLegacyCatalogInSchema;

    /** Creates a context-scoped loader with an empty context-free compatibility catalog. */
    public SkillLoadTool() {
        this(new AtomicReference<>(SkillCatalog.empty()), false);
    }

    /**
     * Creates a loader backed by a legacy context-free catalog reference.
     *
     * <p>This constructor is retained for source and binary compatibility. The supplied reference
     * is never used when a tool call carries a RuntimeContext, preventing it from bypassing the
     * request-scoped skill filter.
     *
     * @deprecated Prefer {@link #SkillLoadTool()} and bind catalogs through {@link
     *     SkillRuntime#install(SkillCatalog, io.agentscope.core.agent.RuntimeContext,
     *     io.agentscope.core.tool.Toolkit)}.
     */
    @Deprecated(since = "2.2.0")
    public SkillLoadTool(AtomicReference<SkillCatalog> catalogRef) {
        this(catalogRef, true);
    }

    SkillLoadTool(
            AtomicReference<SkillCatalog> legacyCatalogRef, boolean exposeLegacyCatalogInSchema) {
        if (legacyCatalogRef == null) {
            throw new IllegalArgumentException("catalogRef must not be null");
        }
        this.legacyCatalogRef = legacyCatalogRef;
        this.exposeLegacyCatalogInSchema = exposeLegacyCatalogInSchema;
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public boolean isSystem() {
        // Framework meta tool (aligned with the core load tool in SkillToolFactory):
        // ungrouped, always visible and callable even under a restricted capability
        // surface / DENY_ALL — per-skill grant decisions live in isSkillGranted.
        return true;
    }

    @Override
    public String getName() {
        return TOOL_NAME;
    }

    @Override
    public String getDescription() {
        return "Read a skill's full instructions/resource using skillId and path; or discover"
                + " visible skills using query (empty lists all) and offset.";
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> skillIdSchema;
        if (exposeLegacyCatalogInSchema) {
            SkillCatalog snapshot = legacyCatalogRef.get();
            List<String> ids = snapshot != null ? snapshot.ids() : List.of();
            skillIdSchema =
                    Map.of(
                            "type", "string",
                            "description", "Unique skill identifier.",
                            "enum", ids);
        } else {
            skillIdSchema =
                    Map.of(
                            "type",
                            "string",
                            "description",
                            "Unique skill identifier listed in the current <available_skills>"
                                    + " block.");
        }
        return Map.of(
                "type", "object",
                "properties",
                        Map.of(
                                "skillId",
                                skillIdSchema,
                                "path",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "Exact file path relative to the skill root: 'SKILL.md'"
                                                + " for instructions, or a referenced resource"
                                                + " such as 'references/guide.md' or"
                                                + " 'scripts/run.py'."),
                                "query",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "Discovery mode: case-insensitive name, ID or description"
                                                + " match; empty lists all visible skills. Omit"
                                                + " skillId/path."),
                                "offset",
                                Map.of(
                                        "type",
                                        "integer",
                                        "minimum",
                                        0,
                                        "description",
                                        "Discovery page offset from the previous response; default"
                                                + " 0.")),
                "required", List.of());
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        try {
            Map<String, Object> input = param.getInput();
            String skillId = stringOrNull(input.get("skillId"));
            String path = stringOrNull(input.get("path"));
            if ((skillId == null || skillId.isEmpty()) && input.containsKey("query")) {
                String query = stringOrNull(input.get("query"));
                if (query == null)
                    return Mono.just(ToolResultBlock.error("query must be a string"));
                Object rawOffset = input.getOrDefault("offset", 0);
                if (!(rawOffset instanceof Number number)
                        || number.doubleValue() < 0
                        || number.doubleValue() != number.intValue()) {
                    return Mono.just(
                            ToolResultBlock.error("offset must be a non-negative integer"));
                }
                String needle = query.toLowerCase(Locale.ROOT);
                List<HarnessSkillEntry> matches =
                        catalogFor(param).all().stream()
                                .filter(entry -> isSkillGranted(param, entry))
                                .filter(
                                        entry ->
                                                (entry.skill().getName()
                                                                + "\n"
                                                                + entry.skill().getSkillId()
                                                                + "\n"
                                                                + entry.skill().getDescription())
                                                        .toLowerCase(Locale.ROOT)
                                                        .contains(needle))
                                .toList();
                return Mono.just(
                        ToolResultBlock.text(
                                new SkillPromptBuilder()
                                        .renderIndex(matches, number.intValue(), query)));
            }
            if (skillId == null || skillId.isEmpty()) {
                return Mono.just(
                        ToolResultBlock.error("Missing or empty required parameter: skillId"));
            }
            if (path == null || path.isEmpty()) {
                return Mono.just(
                        ToolResultBlock.error("Missing or empty required parameter: path"));
            }

            SkillCatalog catalog = catalogFor(param);
            HarnessSkillEntry entry = catalog.get(skillId);
            if (entry == null) {
                return Mono.just(ToolResultBlock.error(skillNotFound(skillId)));
            }
            if (!isSkillGranted(param, entry)) {
                return Mono.just(ToolResultBlock.error(skillNotFound(skillId)));
            }

            return Mono.just(loadOne(entry, path));
        } catch (Exception e) {
            log.error("load_skill_through_path failed", e);
            return Mono.just(ToolResultBlock.error(e.getMessage()));
        }
    }

    /**
     * Grant gate for skill loading. Defense in depth on top of the catalog boundary: the
     * per-call catalog installed by the skill middleware is already grant-filtered, this check
     * also covers catalogs installed through other paths. A missing surface means the call never
     * entered an agent {@code call()} funnel: treat it as unrestricted — direct execution is
     * trusted assembler code, the same stance as the core execution gates.
     *
     * @param param the tool call parameters
     * @param entry the resolved catalog entry
     * @return {@code true} when the skill passes the call's grant set
     */
    private boolean isSkillGranted(ToolCallParam param, HarnessSkillEntry entry) {
        CapabilitySurface surface =
                param.getRuntimeContext() != null
                        ? param.getRuntimeContext().get(CapabilitySurface.class)
                        : null;
        if (surface == null || surface.allowsSkill(entry.skill())) {
            return true;
        }
        log.warn(
                "Skill load denied (grant): skillId='{}', userId='{}', sessionId='{}'",
                entry.skill().getName(),
                param.getRuntimeContext().getUserId(),
                param.getRuntimeContext().getSessionId());
        return false;
    }

    /**
     * @param skillId the caller-supplied skill identifier (authoritative for the error echo)
     * @return the not-found error text — byte-identical for unknown and un-granted skills so
     *     the model cannot distinguish existence
     */
    private static String skillNotFound(String skillId) {
        return "Skill not found: '" + skillId + "'. Check the available skills list.";
    }

    private SkillCatalog catalogFor(ToolCallParam param) {
        if (param.getRuntimeContext() != null) {
            return SkillRuntime.catalogFor(param.getRuntimeContext());
        }
        SkillCatalog legacy = legacyCatalogRef.get();
        return legacy != null ? legacy : SkillCatalog.empty();
    }

    private ToolResultBlock loadOne(HarnessSkillEntry entry, String path) {
        AgentSkill skill = entry.skill();

        // 1. Special case: SKILL.md returns the parsed body text.
        if (SKILL_FILE.equals(path)) {
            return ToolResultBlock.text(formatSkillMarkdown(entry));
        }

        // 2. In-memory map (Layer 1/3 host repos + marketplace fully-loaded resources).
        Map<String, String> mem = skill.getResources();
        if (mem != null && mem.containsKey(path)) {
            return ToolResultBlock.text(formatResource(entry, path, mem.get(path)));
        }

        // 3. Lazy fallback (LazyResourceCapable sources, or an origin-dir reader for others).
        if (entry.lazyResources() != null) {
            Optional<String> lazy = entry.lazyResources().read(path);
            if (lazy.isPresent()) {
                return ToolResultBlock.text(formatResource(entry, path, lazy.get()));
            }
        }

        // 3.5 originDir disk read-through (head-only FileSystem/Classpath repo skills):
        // same fallback as the core SkillToolFactory, including the 512KB guard that
        // returns a path hint for oversized resources.
        if (skill.getOriginDir().isPresent()) {
            try {
                Optional<String> disk =
                        SkillFileSystemHelper.readResourceFromDir(skill.getOriginDir().get(), path);
                if (disk.isPresent()) {
                    return ToolResultBlock.text(formatResource(entry, path, disk.get()));
                }
            } catch (SkillFileSystemHelper.ResourceTooLargeException e) {
                return ToolResultBlock.text(tooLargeHint(entry, e));
            }
        }

        // 4. Not found: enumerate both sources so the model sees real options.
        return ToolResultBlock.error(formatNotFound(entry, path));
    }

    // ---------------------------------------------------------------------
    //  Formatting helpers
    // ---------------------------------------------------------------------

    /** Uses a fence longer than every backtick run in the wrapped content. */
    private static String contentFence(String content) {
        int length = 4;
        int run = 0;
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                if (content.charAt(i) == '`') {
                    run++;
                    length = Math.max(length, run + 1);
                } else {
                    run = 0;
                }
            }
        }
        return "`".repeat(length);
    }

    private String formatSkillMarkdown(HarnessSkillEntry entry) {
        AgentSkill skill = entry.skill();
        StringBuilder sb = new StringBuilder();
        sb.append("Successfully loaded skill: ").append(skill.getSkillId()).append("\n\n");
        sb.append("Name: ").append(skill.getName()).append("\n");
        sb.append("Description: ").append(skill.getDescription()).append("\n");
        if (skill.getSource() != null) {
            sb.append("Source: ").append(skill.getSource()).append("\n");
        }
        if (entry.filesRoot() != null && !entry.filesRoot().isBlank()) {
            sb.append("Files root: ").append(entry.filesRoot()).append("\n");
        }
        // Emit the full SKILL.md document (YAML frontmatter + body) so the view the LLM reads
        // matches the bytes that skill_manage(action=patch) operates on. Returning body-only
        // (the previous behaviour) drove patch failures whenever the LLM tried to old_string
        // anything near the frontmatter boundary, since the parser eats that whitespace.
        // Head-only skills do not keep the body resident: read the original from originDir
        // (byte-identical); lazy sources without a disk path (workspace filesystems) read
        // through lazyResources; when neither is available, fall back to reassembly.
        String fullMarkdown;
        if (skill.getSkillContent() != null) {
            fullMarkdown =
                    MarkdownSkillParser.generate(skill.getMetadata(), skill.getSkillContent());
        } else if (skill.getOriginDir().isPresent()) {
            fullMarkdown =
                    SkillFileSystemHelper.readFullMarkdownFromDir(skill.getOriginDir().get());
        } else if (entry.lazyResources() != null) {
            fullMarkdown = entry.lazyResources().read(SKILL_FILE).orElse("");
        } else {
            fullMarkdown = MarkdownSkillParser.generate(skill.getMetadata(), "");
        }
        String fence = contentFence(fullMarkdown);
        sb.append("\nContent (").append("SKILL.md").append("):\n");
        sb.append(fence).append("markdown\n");
        sb.append(fullMarkdown);
        if (!fullMarkdown.endsWith("\n")) {
            sb.append("\n");
        }
        sb.append(fence).append("\n");
        return sb.toString();
    }

    /** Oversized-resource hint: gives the file path and steers the model to shell/read_file
     * (large files are consumed by path, not content). */
    private String tooLargeHint(
            HarnessSkillEntry entry, SkillFileSystemHelper.ResourceTooLargeException e) {
        return "Resource '"
                + e.relPath
                + "' in skill '"
                + entry.skill().getSkillId()
                + "' is too large to inline ("
                + (e.sizeBytes / 1024)
                + "KB, limit "
                + (SkillFileSystemHelper.MAX_INLINE_RESOURCE_BYTES / 1024)
                + "KB).\nFile path: "
                + e.file
                + "\nUse shell or read_file with this path instead of loading its content.";
    }

    private String formatResource(HarnessSkillEntry entry, String path, String content) {
        String fence = contentFence(content);
        StringBuilder sb = new StringBuilder();
        sb.append("Successfully loaded resource from skill: ")
                .append(entry.skill().getSkillId())
                .append("\n");
        sb.append("Resource path: ").append(path).append("\n");
        if (entry.filesRoot() != null && !entry.filesRoot().isBlank()) {
            sb.append("Files root: ").append(entry.filesRoot()).append("\n");
        }
        sb.append("\nContent (").append(path).append("):\n");
        sb.append(fence).append("\n");
        sb.append(content);
        if (content == null || !content.endsWith("\n")) {
            sb.append("\n");
        }
        sb.append(fence).append("\n");
        return sb.toString();
    }

    private String formatNotFound(HarnessSkillEntry entry, String missingPath) {
        StringBuilder sb = new StringBuilder();
        sb.append("Resource not found: '")
                .append(missingPath)
                .append("' in skill '")
                .append(entry.skill().getSkillId())
                .append("'.\n\n");

        LinkedHashSet<String> available = new LinkedHashSet<>();
        available.add(SKILL_FILE);

        Map<String, String> mem = entry.skill().getResources();
        if (mem != null) {
            available.addAll(mem.keySet());
        }

        SkillResources lazy = entry.lazyResources();
        if (lazy != null) {
            try {
                available.addAll(lazy.list());
            } catch (Exception e) {
                log.debug(
                        "lazyResources.list() failed for '{}': {}",
                        entry.skill().getSkillId(),
                        e.getMessage());
            }
        }

        sb.append("Available resources:\n");
        int i = 1;
        List<String> ordered = new ArrayList<>(available);
        for (String p : ordered) {
            sb.append(i++).append(". ").append(p).append("\n");
        }
        return sb.toString();
    }

    private static String stringOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
