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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.skill.AgentSkill;

/**
 * One shell command that the harness attributed to a skill, handed to a {@link
 * SkillCredentialProvider} immediately before the command runs.
 *
 * <p>The attribution is path-based: a command is attributed to a skill when it references that
 * skill's {@code <files-root>} (the absolute root the agent is instructed to use for the skill's
 * scripts). A command that references no skill root is not an invocation and never reaches the
 * provider.
 *
 * @param skill the resolved skill; carries the frontmatter metadata (including any declared
 *     credential requirements and an optional declared version) plus the skill's source and id
 * @param filesRoot the absolute skill root referenced by {@code command}; may be a sandbox path
 *     or a host path, matching the execution environment's shell
 * @param command the command about to execute, after any {@code working_directory} prefixing and
 *     before any credential is injected; the host can inspect it to authorize the invocation
 * @param runtimeContext per-call context carrying the authenticated user and session identity; may
 *     be {@code null} when the framework has no merged context
 */
public record SkillInvocation(
        AgentSkill skill, String filesRoot, String command, RuntimeContext runtimeContext) {

    public SkillInvocation {
        if (skill == null) {
            throw new IllegalArgumentException("skill must not be null");
        }
    }

    /** Returns the skill id, {@code name + "_" + source}, unique within the visible catalog. */
    public String skillId() {
        return skill.getSkillId();
    }

    /** Returns the authenticated user id for this invocation, or {@code null} when unavailable. */
    public String userId() {
        return runtimeContext != null ? runtimeContext.getUserId() : null;
    }
}
