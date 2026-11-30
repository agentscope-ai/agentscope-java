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

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable snapshot of the skills visible to a single {@code onSystemPrompt} pass.
 *
 * <p>Keyed by {@code skillId} (the AgentSkill's {@code name + "_" + source}), insertion-order
 * preserved so the prompt renders skills in compose order.
 */
public final class SkillCatalog {

    private final Map<String, HarnessSkillEntry> entries;

    private SkillCatalog(Map<String, HarnessSkillEntry> entries) {
        this.entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    public static SkillCatalog empty() {
        return new SkillCatalog(Collections.emptyMap());
    }

    public static SkillCatalog of(List<HarnessSkillEntry> orderedEntries) {
        LinkedHashMap<String, HarnessSkillEntry> map = new LinkedHashMap<>();
        for (HarnessSkillEntry e : orderedEntries) {
            if (e == null) {
                continue;
            }
            map.put(e.skill().getSkillId(), e);
        }
        return new SkillCatalog(map);
    }

    /** Lookup by {@code skillId} (name_source). Returns {@code null} when absent. */
    public HarnessSkillEntry get(String skillId) {
        return skillId == null ? null : entries.get(skillId);
    }

    /** All entries in compose order (low-to-high priority). */
    public Collection<HarnessSkillEntry> all() {
        return entries.values();
    }

    /** All skillIds, in compose order. */
    public List<String> ids() {
        return List.copyOf(entries.keySet());
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * Returns the entry whose {@code filesRoot} is referenced by {@code command}, or empty when the
     * command does not invoke a skill.
     *
     * <p>The match is a literal path occurrence, so it does not depend on shell quoting: {@code sh
     * '/workspace/skills/x/scripts/run.sh'} and {@code sh /workspace/skills/x/scripts/run.sh} both
     * match. A workspace-relative spelling of the same root ({@code skills/x/...},
     * {@code .skills-cache/...}) also matches, covering a command run from a
     * {@code working_directory} inside the skill or a relative script path. When several roots are
     * prefixes of one another (for example skill names {@code x} and {@code x-extra}), the longest
     * root wins.
     *
     * @param command the command about to execute
     * @return the attributed entry, or empty when no visible skill root occurs in the command
     */
    public Optional<HarnessSkillEntry> matchCommand(String command) {
        if (command == null || command.isBlank()) {
            return Optional.empty();
        }
        HarnessSkillEntry best = null;
        int bestLength = -1;
        for (HarnessSkillEntry entry : entries.values()) {
            String root = stripTrailingSlashes(entry.filesRoot());
            if (root == null || root.isEmpty()) {
                continue;
            }
            if (root.length() > bestLength && command.contains(root)) {
                best = entry;
                bestLength = root.length();
                continue;
            }
            String relative = workspaceRelative(root);
            if (relative != null && relative.length() > bestLength && command.contains(relative)) {
                best = entry;
                bestLength = relative.length();
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Strips the execution environment's workspace prefix from a skill root, returning the
     * workspace-relative spelling the agent may use when it changes directory. Returns {@code null}
     * when the root carries no recognizable workspace segment.
     */
    private static String workspaceRelative(String root) {
        int skills = root.lastIndexOf("/skills/");
        if (skills >= 0) {
            return root.substring(skills + 1);
        }
        int cache = root.lastIndexOf("/.skills-cache/");
        if (cache >= 0) {
            return root.substring(cache + 1);
        }
        return null;
    }

    private static String stripTrailingSlashes(String path) {
        if (path == null) {
            return null;
        }
        String trimmed = path.strip();
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    public int size() {
        return entries.size();
    }
}
