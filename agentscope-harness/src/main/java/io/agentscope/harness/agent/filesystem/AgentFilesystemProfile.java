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
package io.agentscope.harness.agent.filesystem;

import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;

/**
 * Selects how the agent-facing filesystem relates to the framework's internal metadata namespace.
 *
 * <p>In {@link #SHELL_WORKSPACE} mode the file tools and the shell share one real workspace or
 * sandbox filesystem ({@code workspaceFs}). Metadata routes such as {@code memory/}, {@code skills/}
 * and {@code MEMORY.md} stay on {@code platformFs}, which is only used by framework services and
 * semantic tools. Shell cannot route paths — commands, scripts, configuration files and binaries
 * can contain paths in ways no wrapper can rewrite — so metadata must not appear in the path space
 * the shell and file tools share.
 *
 * <p>In {@link #VIRTUAL_ROUTED} mode there is no shell. The agent sees a single self-consistent
 * virtual filesystem: the routed {@link CompositeFilesystem} is both {@code workspaceFs} and {@code
 * platformFs}, so metadata paths are ordinary virtual paths.
 *
 * <p>{@link #AUTO} derives the mode from the configured backend: a shell-capable primary backend
 * selects {@link #SHELL_WORKSPACE}, everything else selects {@link #VIRTUAL_ROUTED}.
 */
public enum AgentFilesystemProfile {

    /** Derive the profile from the configured backend's shell capability. */
    AUTO,

    /** No shell: file tools use the routed virtual filesystem, including metadata routes. */
    VIRTUAL_ROUTED,

    /** Shell: file tools and shell use the primary real filesystem; metadata stays internal. */
    SHELL_WORKSPACE;

    /**
     * Resolves the concrete filesystem layout for {@code platformFs}, the routed filesystem built
     * by the harness builder.
     */
    public Layout resolve(AbstractFilesystem platformFs) {
        AbstractFilesystem backend = FilesystemUtils.primaryBackend(platformFs);
        boolean shellCapable = backend instanceof AbstractSandboxFilesystem;
        if (this == SHELL_WORKSPACE && !shellCapable) {
            throw new IllegalArgumentException(
                    "SHELL_WORKSPACE requires a shell-capable primary backend; configure a sandbox"
                            + " or local-with-shell filesystem, or use VIRTUAL_ROUTED/AUTO.");
        }
        boolean shellWorkspace = this == SHELL_WORKSPACE || (this == AUTO && shellCapable);
        AbstractFilesystem workspaceFs = shellWorkspace ? backend : platformFs;
        return new Layout(workspaceFs, platformFs, shellWorkspace, shellCapable);
    }

    /**
     * @param workspaceFs filesystem exposed to file tools, artifact delivery and shell
     * @param platformFs filesystem used internally by workspace, memory, skill, plan and thread
     *     services
     * @param shellWorkspace whether the agent-facing path space is the real shell workspace
     * @param shellCapable whether the primary backend can execute shell commands
     */
    public record Layout(
            AbstractFilesystem workspaceFs,
            AbstractFilesystem platformFs,
            boolean shellWorkspace,
            boolean shellCapable) {

        /** Whether a shell tool may be registered for this layout. */
        public boolean shellEnabled() {
            return shellWorkspace
                    && shellCapable
                    && workspaceFs instanceof AbstractSandboxFilesystem;
        }
    }
}
