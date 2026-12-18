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
package io.agentscope.core.tool.builtin;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Granular built-in task management tools ({@code TaskCreate}, {@code TaskGet}, {@code TaskList},
 * {@code TaskUpdate}) operating on {@link AgentState#getTasksContext()}.
 *
 * <p>Unlike {@link TodoTools} ({@code todo_write}), which replaces the entire task list on every
 * call, these tools manipulate individual {@link Task} records by ID, support owner claims,
 * key-level metadata merges (with {@code null} deletion), permanent deletion with cascading
 * dependency cleanup, and bidirectional {@code blocks} / {@code blockedBy} edges with automatic
 * unblocking when upstream tasks complete.
 *
 * <p>All mutations preserve {@link TaskContextState} revision tracking and the single {@code
 * in_progress} invariant, and interoperate with {@link TodoTools}. This tool set is distinct from
 * the harness {@code TaskTool}, which manages background subagent runs.
 */
public class TaskTools {

    private static final String TASK_CREATE_DESCRIPTION =
            """
            Use this tool to create a task in the structured task list for your current session.
            All newly created tasks start with status `pending` and receive a server-assigned ID.

            ## When to Use This Tool
            - Complex multi-step tasks (3+ distinct steps) or non-trivial planning work
            - When the user provides multiple tasks, new requirements, or explicitly requests a
              task list
            - To capture newly discovered follow-up tasks during execution

            ## When NOT to Use This Tool
            - Skip for a single straightforward task (<3 trivial steps)
            - Skip for purely conversational or informational requests where tracking adds no value

            ## Workflow & Tips
            - Use clear, actionable subjects in imperative form and describe what needs to be done.
            - Check `TaskList` first to avoid creating duplicate tasks.
            - Use `TaskUpdate` to mark a task `in_progress` before starting work, update it to
              `completed` promptly once finished, set dependencies (`add_blocks` /
              `add_blocked_by`), or claim ownership (`owner`).
            """;

    private static final String TASK_GET_DESCRIPTION =
            """
            Retrieve a single task by its ID from the session task list, returning full details
            including subject, status, description, owner, blocks, blockedBy, and metadata.

            ## When to Use This Tool
            - Before starting work on a task, to read its complete requirements and context
            - To inspect upstream and downstream dependencies (`blockedBy` and `blocks`)

            ## Tips
            - Verify a task's `blockedBy` list is empty before beginning work on it.
            - Use `TaskList` to view all tasks in summary form.
            """;

    private static final String TASK_LIST_DESCRIPTION =
            """
            List summary entries for tasks in the current session, optionally filtered by status
            (`pending`, `in_progress`, or `completed`).

            ## When to Use This Tool
            - To find available tasks (`pending`, unowned, and not blocked) or check overall progress
            - After completing a task, to check for newly unblocked work
            - Prefer available tasks in list order unless dependencies dictate otherwise; use
              `TaskGet` to inspect additional metadata such as priority

            Returns each task's ID, status, subject, owner (if assigned), and blocking task IDs.
            Use `TaskGet` with a specific task ID to inspect full details.
            """;

    private static final String TASK_UPDATE_DESCRIPTION =
            """
            Update one or more fields of an existing task by ID.

            ## Completion & Status Rules
            - Valid statuses are `pending`, `in_progress`, and `completed` (or `deleted` to remove).
              The typical progression is `pending` -> `in_progress` -> `completed`.
            - At most one task may be `in_progress` at a time.
            - Before setting a task to `in_progress`, verify its `blockedBy` list is empty.
            - ONLY mark a task `completed` when it is fully accomplished; never mark `completed` if
              tests are failing, implementation is partial, or unresolved errors/blockers remain.
            - If an `in_progress` task becomes blocked, do not mark it `completed`. Either keep it
              `in_progress` while resolving the blocker in place, or create/identify the follow-up
              task, record it with `add_blocked_by`, and then return the blocked task to `pending`
              before marking another task `in_progress`.
            - Read a task's latest state with `TaskGet` before updating it.

            ## Fields You Can Update
            - **status**: `pending`, `in_progress`, `completed`, or `deleted`. Marking a task
              `completed` automatically removes its ID from all downstream tasks' `blockedBy` lists;
              reopening a completed task restores those reverse dependencies. Setting `deleted`
              permanently removes the task and strips its ID from every other task's `blocks` and
              `blockedBy` lists.
            - **subject**: New title for the task.
            - **description**: New detailed description.
            - **owner**: Claim or reassign the task owner (blank clears owner).
            - **metadata**: Key-level merge into existing metadata; set a key to `null` to delete
              that key.
            - **add_blocks**: Task IDs that cannot start until this task completes. Dependency IDs
              must reference existing tasks and must not reference the task itself.
            - **add_blocked_by**: Task IDs that must complete before this task can start. Dependency
              IDs must reference existing tasks and must not reference the task itself.
            """;

    /**
     * Appends a single {@code pending} task with a server-assigned sequential ID.
     *
     * @param subject brief task title (required, non-blank)
     * @param description detailed task description (required)
     * @param metadata optional arbitrary metadata (entries with {@code null} values are omitted)
     * @param state injected {@link AgentState}
     * @return tool result containing the created task ID and subject
     */
    @Tool(
            name = "TaskCreate",
            description = TASK_CREATE_DESCRIPTION,
            stateInjected = true,
            readOnly = false,
            concurrencySafe = false)
    public ToolResultBlock taskCreate(
            @ToolParam(name = "subject", description = "A brief title for the task") String subject,
            @ToolParam(name = "description", description = "What needs to be done")
                    String description,
            @ToolParam(
                            name = "metadata",
                            description = "Arbitrary metadata to attach to the task",
                            required = false)
                    Map<String, Object> metadata,
            AgentState state) {
        if (state == null) {
            return ToolResultBlock.error("Agent state unavailable; cannot create task.");
        }
        if (subject == null || subject.isBlank()) {
            return ToolResultBlock.error("Task subject must not be blank.");
        }
        if (description == null) {
            return ToolResultBlock.error("Task description must not be null.");
        }

        Map<String, Object> sanitizedMetadata = sanitizeCreateMetadata(metadata);
        if (sanitizedMetadata == null && metadata != null) {
            return ToolResultBlock.error("Task metadata must not contain null keys.");
        }

        TaskContextState ctx = state.getTasksContext();
        TaskContextState snapshot = ctx.snapshot();
        List<Task> existing = snapshot.getTasks();
        String nextId = nextSequentialId(existing);

        Task created =
                Task.builder()
                        .id(nextId)
                        .subject(subject)
                        .description(description)
                        .state(Task.State.PENDING)
                        .metadata(
                                sanitizedMetadata == null || sanitizedMetadata.isEmpty()
                                        ? null
                                        : sanitizedMetadata)
                        .build();

        List<Task> updated = new ArrayList<>(existing.size() + 1);
        updated.addAll(existing);
        updated.add(created);
        ctx.replaceTasks(updated, snapshot.getRevision());

        return success("Task (id=" + nextId + ") created successfully: " + created.getSubject());
    }

    /**
     * Retrieves a single task by ID with full details.
     *
     * @param taskId ID of the task to retrieve
     * @param state injected {@link AgentState}
     * @return tool result with full task details, or an error if not found
     */
    @Tool(
            name = "TaskGet",
            description = TASK_GET_DESCRIPTION,
            stateInjected = true,
            readOnly = true,
            concurrencySafe = true)
    public ToolResultBlock taskGet(
            @ToolParam(name = "task_id", description = "The ID of the task to retrieve")
                    String taskId,
            AgentState state) {
        if (state == null) {
            return ToolResultBlock.error("Agent state unavailable; cannot get task.");
        }
        if (taskId == null || taskId.isBlank()) {
            return ToolResultBlock.error("Task ID must not be blank.");
        }

        Task found = null;
        for (Task task : state.getTasksContext().getTasks()) {
            if (taskId.equals(task.getId())) {
                if (found != null) {
                    return ToolResultBlock.error(
                            "Ambiguous duplicate task ID (id="
                                    + taskId
                                    + "); cannot safely retrieve a single task.");
                }
                found = task;
            }
        }
        if (found == null) {
            return ToolResultBlock.error("Task not found: " + taskId);
        }

        List<String> lines = new ArrayList<>();
        lines.add("Task (id=" + found.getId() + "): " + found.getSubject());
        lines.add("Status: " + found.getState().getWire());
        lines.add("Description: " + found.getDescription());
        if (found.getOwner() != null && !found.getOwner().isBlank()) {
            lines.add("Owner: " + found.getOwner());
        }
        if (!found.getBlockedBy().isEmpty()) {
            lines.add("Blocked by: " + formatIdRefs(found.getBlockedBy()));
        }
        if (!found.getBlocks().isEmpty()) {
            lines.add("Blocks: " + formatIdRefs(found.getBlocks()));
        }
        if (!found.getMetadata().isEmpty()) {
            lines.add("Metadata: " + found.getMetadata());
        }
        return success(String.join("\n", lines));
    }

    /**
     * Lists summary entries for tasks in the current session, with an optional status filter.
     *
     * @param status optional status filter ({@code pending}, {@code in_progress}, or {@code
     *     completed})
     * @param state injected {@link AgentState}
     * @return tool result containing formatted task summaries
     */
    @Tool(
            name = "TaskList",
            description = TASK_LIST_DESCRIPTION,
            stateInjected = true,
            readOnly = true,
            concurrencySafe = true)
    public ToolResultBlock taskList(
            @ToolParam(
                            name = "status",
                            description =
                                    "Optional status filter: pending, in_progress, or completed",
                            required = false)
                    String status,
            AgentState state) {
        if (state == null) {
            return ToolResultBlock.error("Agent state unavailable; cannot list tasks.");
        }

        Task.State filter = null;
        if (status != null && !status.isBlank()) {
            filter = parseTaskState(status);
            if (filter == null) {
                return ToolResultBlock.error(
                        "Invalid status filter '"
                                + status
                                + "'. Allowed: pending, in_progress, completed.");
            }
        }

        List<Task> tasks = state.getTasksContext().getTasks();
        List<String> lines = new ArrayList<>();
        for (Task task : tasks) {
            if (filter != null && task.getState() != filter) {
                continue;
            }
            String owner =
                    task.getOwner() != null && !task.getOwner().isBlank()
                            ? "(" + task.getOwner() + ")"
                            : "";
            String blocked =
                    !task.getBlockedBy().isEmpty()
                            ? "[blocked by " + String.join(", ", task.getBlockedBy()) + "]"
                            : "";
            lines.add(
                    task.getId()
                            + " ["
                            + task.getState().getWire()
                            + "] "
                            + task.getSubject()
                            + owner
                            + blocked);
        }

        if (lines.isEmpty()) {
            return success("No tasks available.");
        }
        return success(String.join("\n", lines));
    }

    /**
     * Updates individual fields of a task, manages bidirectional dependencies with automatic
     * unblocking on completion, or permanently deletes a task with cascading dependency cleanup.
     *
     * @param taskId ID of the task to update
     * @param subject optional new subject
     * @param description optional new description
     * @param status optional new status ({@code pending}, {@code in_progress}, {@code completed},
     *     or {@code deleted})
     * @param owner optional new owner (blank clears owner)
     * @param metadata optional metadata patch (keys with {@code null} values are deleted)
     * @param addBlocks optional list of task IDs blocked by this task
     * @param addBlockedBy optional list of task IDs blocking this task
     * @param state injected {@link AgentState}
     * @return tool result describing the applied updates
     */
    @Tool(
            name = "TaskUpdate",
            description = TASK_UPDATE_DESCRIPTION,
            stateInjected = true,
            readOnly = false,
            concurrencySafe = false)
    public ToolResultBlock taskUpdate(
            @ToolParam(name = "task_id", description = "The task id.") String taskId,
            @ToolParam(name = "subject", description = "New subject for the task", required = false)
                    String subject,
            @ToolParam(
                            name = "description",
                            description = "New description for the task",
                            required = false)
                    String description,
            @ToolParam(
                            name = "status",
                            description =
                                    "New status for the task: pending, in_progress, completed, or"
                                            + " deleted",
                            required = false)
                    String status,
            @ToolParam(name = "owner", description = "New owner for the task", required = false)
                    String owner,
            @ToolParam(
                            name = "metadata",
                            description =
                                    "Metadata keys to merge into the task. Set a key to null to"
                                            + " delete it.",
                            required = false)
                    Map<String, Object> metadata,
            @ToolParam(
                            name = "add_blocks",
                            description = "Task IDs that this task blocks",
                            required = false)
                    List<String> addBlocks,
            @ToolParam(
                            name = "add_blocked_by",
                            description = "Task IDs that block this task",
                            required = false)
                    List<String> addBlockedBy,
            AgentState state) {
        if (state == null) {
            return ToolResultBlock.error("Agent state unavailable; cannot update task.");
        }
        if (taskId == null || taskId.isBlank()) {
            return ToolResultBlock.error("Task ID must not be blank.");
        }

        TaskContextState ctx = state.getTasksContext();
        TaskContextState snapshot = ctx.snapshot();
        List<Task> existing = snapshot.getTasks();

        int targetIndex = -1;
        Map<String, Integer> idToIndex = new LinkedHashMap<>();
        Set<String> duplicateIds = new LinkedHashSet<>();
        for (int i = 0; i < existing.size(); i++) {
            Task t = existing.get(i);
            if (idToIndex.put(t.getId(), i) != null) {
                duplicateIds.add(t.getId());
            }
            if (taskId.equals(t.getId()) && targetIndex < 0) {
                targetIndex = i;
            }
        }
        if (targetIndex < 0) {
            return ToolResultBlock.error(
                    "TaskNotFoundError: The task (id=" + taskId + ") does not exist.");
        }
        if (duplicateIds.contains(taskId)) {
            return ToolResultBlock.error(
                    "Ambiguous duplicate task ID (id="
                            + taskId
                            + "); cannot safely update or delete task.");
        }

        boolean deleteRequested = false;
        Task.State parsedStatus = null;
        if (status != null && !status.isBlank()) {
            String normalizedStatus = status.trim();
            if ("deleted".equalsIgnoreCase(normalizedStatus)) {
                deleteRequested = true;
            } else {
                parsedStatus = parseTaskState(normalizedStatus);
                if (parsedStatus == null) {
                    return ToolResultBlock.error(
                            "Invalid status '"
                                    + status
                                    + "'. Allowed: pending, in_progress, completed, deleted.");
                }
            }
        }

        if (subject != null && subject.isBlank()) {
            return ToolResultBlock.error("Task subject must not be blank.");
        }

        String depError =
                validateDependencyIds(taskId, addBlocks, idToIndex.keySet(), duplicateIds);
        if (depError != null) {
            return ToolResultBlock.error(depError);
        }
        depError = validateDependencyIds(taskId, addBlockedBy, idToIndex.keySet(), duplicateIds);
        if (depError != null) {
            return ToolResultBlock.error(depError);
        }

        if (hasNullKey(metadata)) {
            return ToolResultBlock.error("Task metadata must not contain null keys.");
        }

        if (deleteRequested) {
            List<Task> remaining = new ArrayList<>(existing.size() - 1);
            for (int i = 0; i < existing.size(); i++) {
                if (i == targetIndex) {
                    continue;
                }
                Task other = existing.get(i);
                List<String> cleanedBlocks = removeId(other.getBlocks(), taskId);
                List<String> cleanedBlockedBy = removeId(other.getBlockedBy(), taskId);
                if (cleanedBlocks.size() != other.getBlocks().size()
                        || cleanedBlockedBy.size() != other.getBlockedBy().size()) {
                    remaining.add(
                            copyTask(other)
                                    .blocks(cleanedBlocks)
                                    .blockedBy(cleanedBlockedBy)
                                    .build());
                } else {
                    remaining.add(other);
                }
            }
            ctx.replaceTasks(remaining, snapshot.getRevision());
            return success("Task (id=" + taskId + ") has been deleted.");
        }

        if (parsedStatus == Task.State.IN_PROGRESS) {
            for (int i = 0; i < existing.size(); i++) {
                Task other = existing.get(i);
                if (i != targetIndex && other.getState() == Task.State.IN_PROGRESS) {
                    return ToolResultBlock.error(
                            "At most one task may be in_progress at a time (task id="
                                    + other.getId()
                                    + " is already in_progress).");
                }
            }
        }

        List<MutableTask> working = new ArrayList<>(existing.size());
        for (Task t : existing) {
            working.add(new MutableTask(t));
        }

        MutableTask target = working.get(targetIndex);
        List<String> updatedFields = new ArrayList<>();

        if (subject != null) {
            target.subject = subject;
            updatedFields.add("subject");
        }
        if (description != null) {
            target.description = description;
            updatedFields.add("description");
        }
        if (parsedStatus != null) {
            boolean wasCompleted = target.state == Task.State.COMPLETED;
            target.state = parsedStatus;
            updatedFields.add("status");
            if (parsedStatus == Task.State.COMPLETED) {
                for (MutableTask other : working) {
                    other.blockedBy.removeIf(taskId::equals);
                }
            } else if (wasCompleted) {
                for (String blockedId : target.blocks) {
                    Integer blockedIndex = idToIndex.get(blockedId);
                    if (blockedIndex != null && !duplicateIds.contains(blockedId)) {
                        MutableTask dependent = working.get(blockedIndex);
                        if (!dependent.blockedBy.contains(taskId)) {
                            dependent.blockedBy.add(taskId);
                        }
                    }
                }
            }
        }
        if (addBlocks != null && !addBlocks.isEmpty()) {
            boolean addedAny = false;
            for (String blockId : new LinkedHashSet<>(addBlocks)) {
                MutableTask blocked = working.get(idToIndex.get(blockId));
                if (addEdge(target, blocked)) {
                    addedAny = true;
                }
            }
            if (addedAny) {
                updatedFields.add("add_blocks");
            }
        }
        if (addBlockedBy != null && !addBlockedBy.isEmpty()) {
            boolean addedAny = false;
            for (String blockerId : new LinkedHashSet<>(addBlockedBy)) {
                MutableTask blocker = working.get(idToIndex.get(blockerId));
                if (addEdge(blocker, target)) {
                    addedAny = true;
                }
            }
            if (addedAny) {
                updatedFields.add("add_blocked_by");
            }
        }
        if (owner != null) {
            target.owner = owner.isBlank() ? null : owner;
            updatedFields.add("owner");
        }
        if (metadata != null && !metadata.isEmpty()) {
            for (Map.Entry<String, Object> entry : metadata.entrySet()) {
                if (entry.getValue() == null) {
                    target.metadata.remove(entry.getKey());
                } else {
                    target.metadata.put(entry.getKey(), entry.getValue());
                }
            }
            updatedFields.add("metadata");
        }

        if (!updatedFields.isEmpty()) {
            List<Task> rebuilt = new ArrayList<>(working.size());
            for (MutableTask m : working) {
                rebuilt.add(m.toTask());
            }
            ctx.replaceTasks(rebuilt, snapshot.getRevision());
        }

        StringBuilder response = new StringBuilder();
        if (!updatedFields.isEmpty()) {
            response.append("Update task (id=")
                    .append(taskId)
                    .append(") ")
                    .append(String.join(", ", updatedFields))
                    .append('.');
        } else {
            response.append("No updates were made to the task (id=")
                    .append(taskId)
                    .append(
                            "). Make sure you provided at least one field to update and the values"
                                    + " are correct.");
        }

        if (target.state == Task.State.COMPLETED) {
            response.append(
                    "\n\nTask completed. Call TaskList now to find your next available task or see"
                            + " if your work unblocked others.");
        }

        return success(response.toString());
    }

    private static String nextSequentialId(List<Task> existing) {
        BigInteger maxNumeric = BigInteger.ZERO;
        for (Task t : existing) {
            try {
                BigInteger parsed = new BigInteger(t.getId());
                if (parsed.compareTo(maxNumeric) > 0) {
                    maxNumeric = parsed;
                }
            } catch (NumberFormatException ignored) {
                // Ignore non-numeric IDs (e.g. legacy UUIDs from todo_write).
            }
        }
        return maxNumeric.add(BigInteger.ONE).toString();
    }

    private static Map<String, Object> sanitizeCreateMetadata(Map<String, Object> metadata) {
        if (metadata == null) {
            return Map.of();
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (entry.getKey() == null) {
                return null;
            }
            if (entry.getValue() != null) {
                sanitized.put(entry.getKey(), entry.getValue());
            }
        }
        return sanitized;
    }

    private static String validateDependencyIds(
            String selfId,
            List<String> targetIds,
            Set<String> existingIds,
            Set<String> duplicateIds) {
        if (targetIds == null) {
            return null;
        }
        for (String targetId : targetIds) {
            if (targetId == null || targetId.isBlank()) {
                return "Dependency task ID must not be blank.";
            }
            if (selfId.equals(targetId)) {
                return "Task (id=" + selfId + ") cannot depend on itself.";
            }
            if (!existingIds.contains(targetId)) {
                return "TaskNotFoundError: Referenced task (id=" + targetId + ") does not exist.";
            }
            if (duplicateIds.contains(targetId)) {
                return "Ambiguous duplicate referenced task ID (id=" + targetId + ").";
            }
        }
        return null;
    }

    private static boolean hasNullKey(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (entry.getKey() == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds a bidirectional dependency edge: {@code blocker} blocks {@code blocked}. Completed
     * blockers never re-enter {@code blocked.blockedBy}.
     */
    private static boolean addEdge(MutableTask blocker, MutableTask blocked) {
        boolean changed = false;
        if (!blocker.blocks.contains(blocked.id)) {
            blocker.blocks.add(blocked.id);
            changed = true;
        }
        if (blocker.state != Task.State.COMPLETED && !blocked.blockedBy.contains(blocker.id)) {
            blocked.blockedBy.add(blocker.id);
            changed = true;
        }
        return changed;
    }

    private static List<String> removeId(List<String> ids, String toRemove) {
        List<String> result = new ArrayList<>(ids.size());
        for (String id : ids) {
            if (!toRemove.equals(id)) {
                result.add(id);
            }
        }
        return result;
    }

    private static Task.Builder copyTask(Task task) {
        return Task.builder()
                .id(task.getId())
                .subject(task.getSubject())
                .description(task.getDescription())
                .state(task.getState())
                .createdAt(task.getCreatedAt())
                .owner(task.getOwner())
                .metadata(task.getMetadata().isEmpty() ? null : task.getMetadata())
                .blocks(task.getBlocks())
                .blockedBy(task.getBlockedBy());
    }

    private static Task.State parseTaskState(String wire) {
        try {
            return Task.State.fromWire(wire.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String formatIdRefs(List<String> ids) {
        List<String> formatted = new ArrayList<>(ids.size());
        for (String id : ids) {
            formatted.add("#" + id);
        }
        return String.join(", ", formatted);
    }

    private static ToolResultBlock success(String text) {
        return ToolResultBlock.of(TextBlock.builder().text(text).build())
                .withState(ToolResultState.SUCCESS);
    }

    private static final class MutableTask {
        final String id;
        final String createdAt;
        String subject;
        String description;
        Task.State state;
        String owner;
        final Map<String, Object> metadata;
        final List<String> blocks;
        final List<String> blockedBy;

        MutableTask(Task task) {
            this.id = task.getId();
            this.createdAt = task.getCreatedAt();
            this.subject = task.getSubject();
            this.description = task.getDescription();
            this.state = task.getState();
            this.owner = task.getOwner();
            this.metadata = new LinkedHashMap<>(task.getMetadata());
            this.blocks = new ArrayList<>(task.getBlocks());
            this.blockedBy = new ArrayList<>(task.getBlockedBy());
        }

        Task toTask() {
            return Task.builder()
                    .id(id)
                    .createdAt(createdAt)
                    .subject(subject)
                    .description(description)
                    .state(state)
                    .owner(owner)
                    .metadata(metadata.isEmpty() ? null : metadata)
                    .blocks(blocks)
                    .blockedBy(blockedBy)
                    .build();
        }
    }
}
