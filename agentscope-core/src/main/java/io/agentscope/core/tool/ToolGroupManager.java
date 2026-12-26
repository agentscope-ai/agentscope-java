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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages tool groups and their activation states.
 */
class ToolGroupManager {

    private static final Logger logger = LoggerFactory.getLogger(ToolGroupManager.class);

    private final Object groupLock = new Object();
    private final Map<String, ToolGroup> toolGroups = new ConcurrentHashMap<>(); // group -> tools
    private final Map<String, Set<String>> tools = new ConcurrentHashMap<>(); // tool -> groups
    private volatile List<String> activeGroups = new CopyOnWriteArrayList<>();

    static Object lockFor(ToolGroupManager manager) {
        if (manager == null) {
            return ToolGroupManager.class;
        }
        return manager.groupLock != null ? manager.groupLock : manager;
    }

    /**
     * Create tool groups and record them in the manager.
     *
     * @param groupName Name of the tool group
     * @param description Description of the tool group for the agent to understand
     * @param active Whether the tool group is active by default
     * @throws IllegalArgumentException if group already exists
     */
    public void createToolGroup(String groupName, String description, boolean active) {
        createToolGroup(groupName, description, active, ToolGroupScope.META);
    }

    /**
     * Create tool groups with explicit scope.
     *
     * @param groupName Name of the tool group
     * @param description Description of the tool group for the agent to understand
     * @param active Whether the tool group is active by default
     * @param scope Whether the group is managed by the meta tool ({@link ToolGroupScope#META})
     *              or by developer code ({@link ToolGroupScope#EXTERNAL})
     * @throws IllegalArgumentException if group already exists
     */
    public void createToolGroup(
            String groupName, String description, boolean active, ToolGroupScope scope) {
        synchronized (groupLock) {
            if (toolGroups.containsKey(groupName)) {
                throw new IllegalArgumentException(
                        String.format("Tool group '%s' already exists", groupName));
            }

            ToolGroup group =
                    ToolGroup.builder()
                            .name(groupName)
                            .description(description)
                            .active(active)
                            .scope(scope)
                            .build();

            toolGroups.put(groupName, group);

            if (active && !activeGroups.contains(groupName)) {
                activeGroups.add(groupName);
            }
        }

        logger.info("Created tool group '{}' (scope={}): {}", groupName, scope, description);
    }

    /**
     * Creates a tool group with default active status (true) and META scope.
     *
     * @param groupName Name of the tool group
     * @param description Description of the tool group for the agent to understand
     * @throws IllegalArgumentException if group already exists
     */
    public void createToolGroup(String groupName, String description) {
        createToolGroup(groupName, description, true, ToolGroupScope.META);
    }

    /**
     * Register a pre-built ToolGroup instance (including subclasses like {@link SkillToolGroup}).
     *
     * @param group The tool group to register
     * @throws IllegalArgumentException if a group with the same name already exists
     */
    public void registerToolGroup(ToolGroup group) {
        String groupName = group.getName();
        synchronized (groupLock) {
            if (toolGroups.containsKey(groupName)) {
                throw new IllegalArgumentException(
                        String.format("Tool group '%s' already exists", groupName));
            }
            toolGroups.put(groupName, group);
            if (group.isActive() && !activeGroups.contains(groupName)) {
                activeGroups.add(groupName);
            }
        }
        logger.info(
                "Registered tool group '{}' (scope={}): {}",
                groupName,
                group.getScope(),
                group.getDescription());
    }

    /**
     * Create a {@link SkillToolGroup} bound to a specific skill.
     *
     * @param groupName Name of the tool group
     * @param description Description of the tool group
     * @param active Whether the tool group is active by default
     * @param activateOnSkill The skill name that this group is bound to
     * @throws IllegalArgumentException if group already exists
     */
    public void createSkillToolGroup(
            String groupName, String description, boolean active, String activateOnSkill) {
        SkillToolGroup group =
                SkillToolGroup.skillBuilder()
                        .name(groupName)
                        .description(description)
                        .active(active)
                        .activateOnSkill(activateOnSkill)
                        .build();
        registerToolGroup(group);
    }

    /**
     * Find all {@link SkillToolGroup} instances whose {@code activateOnSkill} matches the given
     * skill name.
     *
     * @param skillName The skill name to match against
     * @return List of matching group names (never null, may be empty)
     */
    public List<String> findSkillToolGroupsByActivateOnSkill(String skillName) {
        if (skillName == null) {
            return List.of();
        }
        return toolGroups.values().stream()
                .filter(
                        g ->
                                g instanceof SkillToolGroup stg
                                        && skillName.equals(stg.getActivateOnSkill()))
                .map(ToolGroup::getName)
                .toList();
    }

    /**
     * Update the active status of tool groups.
     *
     * @param groupNames List of tool group names to update
     * @param active Whether to activate or deactivate
     * @throws IllegalArgumentException if any group doesn't exist
     */
    public void updateToolGroups(List<String> groupNames, boolean active) {
        for (String groupName : groupNames) {
            ToolGroup group = toolGroups.get(groupName);
            if (group == null) {
                throw new IllegalArgumentException(
                        String.format("Tool group '%s' does not exist", groupName));
            }

            group.setActive(active);

            if (active) {
                if (!activeGroups.contains(groupName)) {
                    activeGroups.add(groupName);
                }
            } else {
                activeGroups.remove(groupName);
            }

            logger.info("Tool group '{}' active status set to: {}", groupName, active);
        }
    }

    /**
     * Remove tool groups.
     * Note: Caller is responsible for removing associated tools.
     *
     * @param groupNames List of tool group names to remove
     * @return Set of tool names that were in the removed groups
     */
    public Set<String> removeToolGroups(List<String> groupNames) {
        return removeToolGroups(groupNames, ignored -> {});
    }

    Set<String> removeToolGroups(List<String> groupNames, Consumer<String> beforeOrphan) {
        synchronized (groupLock) {
            Set<String> toolsToRemove = new HashSet<>();

            for (String groupName : groupNames) {
                ToolGroup group = toolGroups.remove(groupName);
                if (group == null) {
                    logger.warn("Tool group '{}' does not exist, skipping removal", groupName);
                    continue;
                }

                // Collect tools from this group
                Set<String> groupTools = group.getTools();

                // Remove group mapping from tool index
                for (String toolName : groupTools) {
                    Set<String> memberships = tools.get(toolName);
                    if (memberships != null
                            && memberships.size() == 1
                            && memberships.contains(groupName)) {
                        beforeOrphan.accept(toolName);
                    }
                    if (removeGroupFromToolIndex(toolName, groupName)) {
                        toolsToRemove.add(toolName);
                    }
                }

                // Remove from active groups
                activeGroups.remove(groupName);

                logger.info(
                        "Removed tool group '{}' with {} tools",
                        groupName,
                        group.getTools().size());
            }

            return toolsToRemove;
        }
    }

    /**
     * Get notes about activated tool groups for display to user/agent.
     *
     * @return Formatted string describing active tool groups
     */
    public String getActivatedNotes() {
        if (activeGroups.isEmpty()) {
            return "No tool groups are currently activated.";
        }

        StringBuilder notes = new StringBuilder("Activated tool groups:\n");
        for (String groupName : activeGroups) {
            ToolGroup group = toolGroups.get(groupName);
            if (group != null) {
                notes.append(String.format("- %s: %s\n", groupName, group.getDescription()));
            }
        }
        return notes.toString();
    }

    /**
     * Get notes about META-scoped tool groups for display to the agent.
     *
     * <p>Only {@link ToolGroupScope#META} groups are included because
     * {@link ToolGroupScope#EXTERNAL} groups are invisible to the meta tool.
     *
     * @return Formatted string describing META-scoped tool groups
     */
    public String getNotes() {
        return getNotes(toolGroups.keySet());
    }

    /**
     * Notes restricted to the given group names (order follows the supplied collection),
     * formatted the same way as the no-arg form — one {@code - name: description} entry per
     * META-scoped group, grouped into active/inactive sections. Used by the grant layer to
     * rebuild the {@code reset_equipped_tools} description from only the activatable groups,
     * so names and descriptions of cut-off groups are not leaked to the model. The no-arg
     * form delegates here with the full key set.
     *
     * @param groupNames the groups to include (unknown names are skipped)
     * @return formatted notes restricted to the supplied groups
     */
    public String getNotes(Collection<String> groupNames) {
        StringBuilder activatedNotes = new StringBuilder("Activated tool groups:\n");
        StringBuilder inactiveNotes = new StringBuilder("Inactive tool groups:\n");
        boolean hasActivatedGroup = false;
        boolean hasInactiveGroup = false;
        if (groupNames != null) {
            for (String groupName : groupNames) {
                ToolGroup group = toolGroups.get(groupName);
                // Unknown names and non-META scopes are invisible to the meta tool (same
                // scope rule as the no-arg form, which delegates with the full key set).
                if (group == null || group.getScope() != ToolGroupScope.META) {
                    continue;
                }
                if (group.isActive()) {
                    hasActivatedGroup = true;
                    activatedNotes.append(
                            String.format("- %s: %s\n", group.getName(), group.getDescription()));
                } else {
                    hasInactiveGroup = true;
                    inactiveNotes.append(
                            String.format("- %s: %s\n", group.getName(), group.getDescription()));
                }
            }
        }
        if (!hasActivatedGroup) {
            activatedNotes.append("No tool groups are currently activated.\n");
        }
        if (!hasInactiveGroup) {
            inactiveNotes.append("No tool groups are currently inactive.\n");
        }
        activatedNotes.append(inactiveNotes);
        return activatedNotes.toString();
    }

    /**
     * Validate that a group exists.
     *
     * @param groupName Group name to validate
     * @throws IllegalArgumentException if group doesn't exist
     */
    public void validateGroupExists(String groupName) {
        // Null guard: a null entry must be rejected with the disguised not-found wording
        // (model input may contain JSON nulls), not with a ConcurrentHashMap NPE.
        if (groupName == null || !toolGroups.containsKey(groupName)) {
            throw new IllegalArgumentException(
                    String.format("Tool group '%s' does not exist", groupName));
        }
    }

    /**
     * Check if a group is active.
     *
     * @param groupName Group name
     * @return true if the group exists and is active
     */
    public boolean isActiveGroup(String groupName) {
        if (groupName == null) {
            return false;
        }
        ToolGroup group = toolGroups.get(groupName);
        return group != null && group.isActive();
    }

    /**
     * Check if a tool is in any active group.
     *
     * <p>If the tool is not in any group, it is considered active by default.
     *
     * <p><b>Legacy single-session API:</b> reads the shared activation flags. Per-call paths use
     * {@link #isActiveTool(String, Collection)}.
     *
     * @param toolName Tool name
     * @return true if ungrouped or in at least one active group
     */
    public boolean isActiveTool(String toolName) {
        if (toolName == null) {
            return false;
        }
        Set<String> groups = tools.get(toolName);
        if (groups == null || groups.isEmpty()) {
            return true;
        }
        for (String groupName : groups) {
            if (isActiveGroup(groupName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Check if a tool is in any of the explicitly supplied active groups.
     *
     * <p>Per-call / stateless variant of {@link #isActiveTool(String)}: callers that track
     * activated groups in their own per-session state resolve availability against that set rather
     * than the shared, concurrently-mutated activation flags. If {@code activeGroups} is {@code
     * null}, this falls back to {@link #isActiveGroup(String)} for the shared flags.
     *
     * <p>If the tool is not in any group, it is considered active by default.
     *
     * @param toolName Tool name
     * @param activeGroups the group names to treat as active (may be {@code null})
     * @return true if ungrouped or in at least one supplied active group
     */
    public boolean isActiveTool(String toolName, Collection<String> activeGroups) {
        if (toolName == null) {
            return false;
        }
        Set<String> groups = tools.get(toolName);
        if (groups == null || groups.isEmpty()) {
            return true;
        }
        for (String g : groups) {
            if (activeGroups != null ? activeGroups.contains(g) : isActiveGroup(g)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Check whether a tool belongs to any group.
     *
     * @param toolName Tool name
     * @return true if the tool is in at least one group
     */
    public boolean isGroupedTool(String toolName) {
        if (toolName == null) {
            return false;
        }
        Set<String> groups = tools.get(toolName);
        return groups != null && !groups.isEmpty();
    }

    /**
     * Get the names of all tool groups with {@link ToolGroupScope#META} scope.
     *
     * @return Set of META-scoped tool group names
     */
    public Set<String> getMetaGroupNames() {
        Set<String> metaNames = new HashSet<>();
        for (ToolGroup group : toolGroups.values()) {
            if (group.getScope() == ToolGroupScope.META) {
                metaNames.add(group.getName());
            }
        }
        return metaNames;
    }

    /**
     * Replace the active set of {@link ToolGroupScope#META} groups with the given list.
     *
     * <p>All META-scoped groups not in {@code toActivate} are deactivated.
     * {@link ToolGroupScope#EXTERNAL} groups are not affected.
     *
     * <p>Legacy single-session API: mutates the shared activation flags. Framework paths now
     * apply the same replacement semantics to the per-session {@code ToolContextState} instead
     * ({@code replaceActivatedGroups}); this method is no longer called by the framework.
     *
     * @param toActivate group names to keep active (must all be META scope)
     */
    public void replaceMetaActiveGroups(List<String> toActivate) {
        // Deactivate all META-scoped groups
        for (ToolGroup group : toolGroups.values()) {
            if (group.getScope() == ToolGroupScope.META && group.isActive()) {
                group.setActive(false);
                activeGroups.remove(group.getName());
            }
        }

        // Activate the specified groups
        for (String name : toActivate) {
            ToolGroup group = toolGroups.get(name);
            if (group != null && group.getScope() == ToolGroupScope.META) {
                group.setActive(true);
                if (!activeGroups.contains(name)) {
                    activeGroups.add(name);
                }
            }
        }
    }

    /**
     * Get all tools that belong to active groups.
     *
     * @return Set of tool names that are in active groups
     */
    public Set<String> getActiveToolNames() {
        Set<String> activeTools = new HashSet<>();
        for (ToolGroup group : toolGroups.values()) {
            if (group.isActive()) {
                activeTools.addAll(group.getTools());
            }
        }
        return activeTools;
    }

    /**
     * Compute the active tool names for an explicitly supplied set of active group names,
     * independent of the shared per-group {@code active} flags.
     *
     * <p>This is the per-call / stateless variant of {@link #getActiveToolNames()}: it lets a
     * caller (e.g. {@code ReActAgent} during a {@code call}) resolve the tool surface from its own
     * {@code (userId, sessionId)} slot's activated groups without mutating or reading the shared
     * activation flags, so concurrent calls on different slots do not interfere.
     *
     * @param activeGroups the group names to treat as active (null/empty yields only ungrouped tools)
     * @return the set of tool names belonging to at least one of the supplied groups
     */
    public Set<String> getActiveToolNames(Collection<String> activeGroups) {
        Set<String> activeTools = new HashSet<>();
        if (activeGroups == null) {
            return activeTools;
        }
        for (String groupName : activeGroups) {
            ToolGroup group = toolGroups.get(groupName);
            if (group != null) {
                activeTools.addAll(group.getTools());
            }
        }
        return activeTools;
    }

    /**
     * Add a tool to a group.
     *
     * @param groupName Group name
     * @param toolName Tool name
     */
    public void addToolToGroup(String groupName, String toolName) {
        addToolToGroupIfPresent(groupName, toolName);
    }

    boolean addToolToGroupIfPresent(String groupName, String toolName) {
        synchronized (groupLock) {
            return addToolToGroupLocked(groupName, toolName);
        }
    }

    private boolean addToolToGroupLocked(String groupName, String toolName) {
        ToolGroup group = toolGroups.get(groupName);
        if (group == null) {
            return false;
        }
        group.addTool(toolName);
        tools.computeIfAbsent(toolName, key -> ConcurrentHashMap.newKeySet()).add(groupName);
        return true;
    }

    /** Records only the group-instance delta owned by one registration transition. */
    record GroupTransition(
            ToolGroup targetGroup,
            ToolGroup addedGroup,
            ToolGroup removedGroup,
            boolean hadGroupsBefore) {
        static final GroupTransition NONE = new GroupTransition(null, null, null, false);
    }

    /**
     * Transitions the registration-assigned group without transiently ungrouping the tool,
     * returning the exact membership delta owned by this transition.
     */
    GroupTransition transitionRegistrationGroup(
            String toolName,
            ToolGroup previousGroup,
            String newGroupName,
            boolean preservePrevious) {
        return transitionRegistrationGroup(
                toolName, previousGroup, newGroupName, preservePrevious, () -> {});
    }

    GroupTransition transitionRegistrationGroup(
            String toolName,
            ToolGroup previousGroup,
            String newGroupName,
            boolean preservePrevious,
            Runnable beforeMutate) {
        synchronized (groupLock) {
            ToolGroup targetGroup = null;
            if (newGroupName != null) {
                targetGroup = toolGroups.get(newGroupName);
                if (targetGroup == null) {
                    throw new IllegalArgumentException(
                            String.format("Tool group '%s' does not exist", newGroupName));
                }
            }
            beforeMutate.run();
            Set<String> previousGroups = getGroupsOfTool(toolName);
            boolean hadGroupsBefore = !previousGroups.isEmpty();
            ToolGroup addedGroup = null;
            if (targetGroup != null) {
                boolean alreadyMember = previousGroups.contains(newGroupName);
                addToolToGroupLocked(newGroupName, toolName);
                if (!alreadyMember) {
                    addedGroup = targetGroup;
                }
            }
            ToolGroup removedGroup = null;
            if (!preservePrevious
                    && previousGroup != null
                    && previousGroup != targetGroup
                    && toolGroups.get(previousGroup.getName()) == previousGroup
                    && previousGroups.contains(previousGroup.getName())) {
                removedGroup = previousGroup;
                removeToolFromGroupLocked(previousGroup.getName(), toolName);
            }
            return new GroupTransition(targetGroup, addedGroup, removedGroup, hadGroupsBefore);
        }
    }

    /**
     * Reverts only the group delta owned by a failed registration transition, checking group
     * instance identity so recreated same-name groups are untouched. Returns {@code false} when the
     * tool was grouped before the transition and no group survives once the transition's added
     * group is discounted.
     */
    boolean rollbackRegistrationGroup(String toolName, GroupTransition transition) {
        synchronized (groupLock) {
            GroupTransition delta = transition != null ? transition : GroupTransition.NONE;
            ToolGroup removed = delta.removedGroup();
            if (removed != null && toolGroups.get(removed.getName()) == removed) {
                addToolToGroupLocked(removed.getName(), toolName);
            }
            ToolGroup added = delta.addedGroup();
            boolean addedStillSame = added != null && toolGroups.get(added.getName()) == added;
            boolean hasSurvivingGroup = false;
            Set<String> currentGroups = tools.get(toolName);
            if (currentGroups != null) {
                for (String groupName : currentGroups) {
                    ToolGroup current = toolGroups.get(groupName);
                    if (current != null && (!addedStillSame || current != added)) {
                        hasSurvivingGroup = true;
                        break;
                    }
                }
            }
            if (delta.hadGroupsBefore() && !hasSurvivingGroup) {
                removeToolFromAllGroupsLocked(toolName);
                return false;
            }
            if (addedStillSame) {
                removeToolFromGroupLocked(added.getName(), toolName);
            }
            return true;
        }
    }

    /**
     * Remove a tool from a group.
     *
     * @param groupName Group name
     * @param toolName Tool name
     */
    public void removeToolFromGroup(String groupName, String toolName) {
        synchronized (groupLock) {
            removeToolFromGroupLocked(groupName, toolName);
        }
    }

    private void removeToolFromGroupLocked(String groupName, String toolName) {
        ToolGroup group = toolGroups.get(groupName);
        if (group != null) {
            group.removeTool(toolName);
            removeGroupFromToolIndex(toolName, groupName);
        }
    }

    /** Removes a deregistered tool from both group indexes. */
    public void removeToolFromAllGroups(String toolName) {
        synchronized (groupLock) {
            removeToolFromAllGroupsLocked(toolName);
        }
    }

    private void removeToolFromAllGroupsLocked(String toolName) {
        Set<String> groupNames = tools.remove(toolName);
        if (groupNames == null) {
            return;
        }
        for (String groupName : groupNames) {
            ToolGroup group = toolGroups.get(groupName);
            if (group != null) {
                group.removeTool(toolName);
            }
        }
    }

    /**
     * Get all tool group names.
     *
     * @return Set of all tool group names
     */
    public Set<String> getToolGroupNames() {
        return new HashSet<>(toolGroups.keySet());
    }

    /**
     * Get active tool group names.
     *
     * @return List of active group names
     */
    public List<String> getActiveGroups() {
        return new ArrayList<>(activeGroups);
    }

    /**
     * Set active groups (for state restoration).
     *
     * <p>This is a full replacement: all existing groups are deactivated first,
     * then only the specified groups are activated.
     *
     * @param activeGroups List of group names to mark as active
     */
    public void setActiveGroups(List<String> activeGroups) {
        // Deactivate all groups first
        for (ToolGroup group : toolGroups.values()) {
            group.setActive(false);
        }

        this.activeGroups = new CopyOnWriteArrayList<>(activeGroups);

        // Activate specified groups
        for (String groupName : activeGroups) {
            ToolGroup group = toolGroups.get(groupName);
            if (group != null) {
                group.setActive(true);
            }
        }
    }

    /**
     * Get a tool group by name.
     *
     * @param groupName Name of the tool group
     * @return ToolGroup or null if not found
     */
    public ToolGroup getToolGroup(String groupName) {
        return toolGroups.get(groupName);
    }

    /**
     * Read-only snapshot of the groups containing {@code toolName}; empty when ungrouped.
     * Group-membership lookup for grant decisions ({@code CapabilitySurface.allowsTool}).
     *
     * @param toolName the tool name to look up
     * @return the set of group names containing the tool; never {@code null}, empty when
     *     ungrouped or unknown
     */
    public Set<String> getGroupsOfTool(String toolName) {
        if (toolName == null) {
            return Set.of();
        }
        Set<String> groups = tools.get(toolName);
        return groups != null ? Set.copyOf(groups) : Set.of();
    }

    /**
     * Copy all tool groups (and their activation state) from this manager to another manager.
     *
     * <p>Groups are deep-copied so the target has independent activation flags; used by {@link
     * Toolkit#copy()} for build-time agent isolation.
     *
     * @param target The target manager to copy tool groups to
     */
    void copyTo(ToolGroupManager target) {
        copyTo(target, () -> {});
    }

    void copyTo(ToolGroupManager target, Runnable whileLocked) {
        synchronized (groupLock) {
            target.tools.clear();
            target.toolGroups.clear();
            for (Map.Entry<String, ToolGroup> entry : toolGroups.entrySet()) {
                target.toolGroups.put(entry.getKey(), entry.getValue().copy());
            }

            for (Map.Entry<String, Set<String>> entry : tools.entrySet()) {
                Set<String> copied = ConcurrentHashMap.newKeySet();
                copied.addAll(entry.getValue());
                target.tools.put(entry.getKey(), copied);
            }

            // Copy activeGroups list
            target.activeGroups = new CopyOnWriteArrayList<>(this.activeGroups);
            whileLocked.run();
        }
    }

    private boolean removeGroupFromToolIndex(String toolName, String groupName) {
        Set<String> groupNames = tools.get(toolName);
        if (groupNames == null) {
            return false;
        }
        groupNames.remove(groupName);
        if (groupNames.isEmpty()) {
            tools.remove(toolName);
            return true;
        }
        return false;
    }
}
