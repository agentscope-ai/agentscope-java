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
package io.agentscope.core.tool;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Represents a named group of tools with activation state.
 *
 * <p>Tool groups allow organizing tools into logical categories and controlling their availability
 * dynamically. Only tools from active groups are made available to agents.
 *
 * <p><b>Usage Example:</b>
 *
 * <pre>{@code
 * ToolGroup adminGroup = ToolGroup.builder()
 *     .name("admin")
 *     .description("Administrative tools")
 *     .active(false) // Start inactive
 *     .build();
 *
 * adminGroup.addTool("delete_user");
 * adminGroup.addTool("modify_permissions");
 * adminGroup.setActive(true); // Activate when needed
 * }</pre>
 */
public class ToolGroup {

    private final String name;
    private final String description;
    private volatile boolean active;
    private final ToolGroupScope scope;
    private final Set<String> tools; // Tool names in this group

    /**
     * Whether this is a system capability exempt from grant-layer trimming. Group-level only:
     * exempts the group's enumeration and activation; member tools are governed by their own
     * {@code system} markers.
     */
    private final boolean system;

    /**
     * Protected constructor for subclass use.
     *
     * @param name The group name (required)
     * @param description The group description
     * @param active Initial activation state
     * @param scope The group scope
     * @param tools Initial set of tool names
     */
    protected ToolGroup(
            String name,
            String description,
            boolean active,
            ToolGroupScope scope,
            Set<String> tools) {
        this(name, description, active, scope, tools, false);
    }

    /**
     * Protected constructor for subclass use, with the system-capability flag.
     *
     * <p>{@code system} is independent of {@code scope} (the activation-ownership axis): a
     * system group bypasses grant-layer trimming while still obeying activation semantics.
     *
     * @param name The group name (required)
     * @param description The group description
     * @param active Initial activation state
     * @param scope The group scope
     * @param tools Initial set of tool names
     * @param system Whether this is a system capability exempt from grant-layer trimming
     */
    protected ToolGroup(
            String name,
            String description,
            boolean active,
            ToolGroupScope scope,
            Set<String> tools,
            boolean system) {
        this.name = Objects.requireNonNull(name, "name cannot be null");
        this.description = description != null ? description : "";
        this.active = active;
        this.scope = scope;
        Set<String> concurrentTools = ConcurrentHashMap.newKeySet();
        concurrentTools.addAll(tools);
        this.tools = concurrentTools;
        this.system = system;
    }

    private ToolGroup(Builder builder) {
        this(
                builder.name,
                builder.description,
                builder.active,
                builder.scope,
                builder.tools,
                builder.system);
    }

    /**
     * Gets the name of this tool group.
     *
     * @return The group name (never null)
     */
    public String getName() {
        return name;
    }

    /**
     * Gets the description of this tool group.
     *
     * @return The group description (empty string if not set)
     */
    public String getDescription() {
        return description;
    }

    /**
     * Checks if this tool group is currently active.
     *
     * @return true if active, false otherwise
     */
    public boolean isActive() {
        return active;
    }

    /**
     * Sets the activation state of this tool group.
     *
     * @param active true to activate, false to deactivate
     */
    public void setActive(boolean active) {
        this.active = active;
    }

    /**
     * Gets the scope of this tool group.
     *
     * @return The group scope ({@link ToolGroupScope#META} or {@link ToolGroupScope#EXTERNAL})
     */
    public ToolGroupScope getScope() {
        return scope;
    }

    /**
     * Whether this group is a system capability exempt from grant-layer (per-user capability)
     * trimming. Group-level only: the group stays enumerable and activatable under any grant
     * set; member tools are NOT exempt unless each is itself marked system. Independent of
     * {@link #getScope()} (the activation-ownership axis).
     *
     * @return {@code true} if this group bypasses grant-layer trimming for enumeration and
     *     activation; {@code false} by default
     */
    public boolean isSystem() {
        return system;
    }

    /**
     * Gets a defensive copy of the tools in this group.
     *
     * @return A new set containing the tool names
     */
    public Set<String> getTools() {
        return new HashSet<>(tools); // Defensive copy
    }

    /**
     * Adds a tool to this group.
     *
     * @param toolName The name of the tool to add
     */
    public void addTool(String toolName) {
        tools.add(toolName);
    }

    /**
     * Removes a tool from this group.
     *
     * @param toolName The name of the tool to remove
     */
    public void removeTool(String toolName) {
        tools.remove(toolName);
    }

    /**
     * Checks if this group contains a specific tool.
     *
     * @param toolName The tool name to check
     * @return true if the tool is in this group, false otherwise
     */
    public boolean containsTool(String toolName) {
        return tools.contains(toolName);
    }

    /**
     * Creates a deep copy of this tool group, preserving the concrete type for subclasses.
     *
     * @return A new ToolGroup (or subclass) instance with the same state
     */
    public ToolGroup copy() {
        return ToolGroup.builder()
                .name(name)
                .description(description)
                .active(active)
                .scope(scope)
                .tools(tools)
                .system(system)
                .build();
    }

    /**
     * Creates a new builder for constructing ToolGroup instances.
     *
     * @return A new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for constructing ToolGroup instances. */
    public static class Builder {

        private String name;
        private String description = "";
        private boolean active = true;
        private ToolGroupScope scope = ToolGroupScope.META;
        private Set<String> tools = new HashSet<>();
        private boolean system = false;

        /**
         * Sets the name of the tool group.
         *
         * @param name The group name (required)
         * @return This builder for method chaining
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets the description of the tool group.
         *
         * @param description The group description
         * @return This builder for method chaining
         */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * Sets the initial activation state.
         *
         * @param active true for active (default), false for inactive
         * @return This builder for method chaining
         */
        public Builder active(boolean active) {
            this.active = active;
            return this;
        }

        /**
         * Sets the scope of the tool group.
         *
         * @param scope {@link ToolGroupScope#META} (default) for agent-managed,
         *              {@link ToolGroupScope#EXTERNAL} for developer-managed
         * @return This builder for method chaining
         */
        public Builder scope(ToolGroupScope scope) {
            this.scope = scope;
            return this;
        }

        /**
         * Sets the initial set of tools in this group.
         *
         * @param tools The tool names (a defensive copy will be made)
         * @return This builder for method chaining
         */
        public Builder tools(Set<String> tools) {
            this.tools = new HashSet<>(tools);
            return this;
        }

        /**
         * Marks the group as a system capability exempt from grant-layer (per-user capability)
         * trimming — group-level only: enumeration and activation stay available under any
         * grant set, while member tools are exempt only when each is itself marked system.
         * Independent of {@link #scope(ToolGroupScope)}.
         *
         * @param system true to exempt this group's enumeration/activation from grant-layer
         *     trimming
         * @return This builder for method chaining
         */
        public Builder system(boolean system) {
            this.system = system;
            return this;
        }

        /**
         * Builds a new ToolGroup with the configured settings.
         *
         * @return A new ToolGroup instance
         * @throws NullPointerException if name is null
         */
        public ToolGroup build() {
            return new ToolGroup(this);
        }
    }
}
