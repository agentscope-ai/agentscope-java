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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Locale;
import java.util.Objects;

/**
 * Unified tool for background task lifecycle management. Combines task result retrieval,
 * cancellation, and listing into a single tool class.
 *
 * <ul>
 *   <li>{@code task_output} — retrieve result (blocking or non-blocking)
 *   <li>{@code task_cancel} — cancel a running task
 *   <li>{@code task_list} — list all tracked tasks with optional status filter
 * </ul>
 *
 * <p>All operations are scoped to the current parent session ID via {@link RuntimeContext}. The
 * {@link TaskRepository} handles fallback to workspace-persisted records when no local future
 * exists (cross-node or post-restart scenarios).
 */
public class TaskTool {

    private static final DateTimeFormatter ISO_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final TaskRepository taskRepository;

    public TaskTool(TaskRepository taskRepository) {
        this.taskRepository = taskRepository;
    }

    @Tool(
            name = "task_output",
            timeoutManaged = true,
            description =
                    "Read the full output of an existing background task. Reading does not start,"
                        + " resume, or re-run work. The task was created by agent_spawn/agent_send"
                        + " or sessions_spawn/sessions_send with timeout_seconds=0. Prefer"
                        + " block=false to check status without waiting. Use block=true only for"
                        + " one specific task you are ready to block on. For several async subagent"
                        + " tasks, prefer wait_async_results(task_ids=...) or"
                        + " wait_async_results(wait_all=true) when you need a barrier. A returned"
                        + " task ID is immediately queryable. not_found is a tracking/scope error,"
                        + " never evidence that work is running.")
    public ToolResultBlock taskOutput(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "task_id",
                            description =
                                    "The task_id returned by agent_spawn or agent_send when"
                                            + " timeout_seconds was 0")
                    String taskId,
            @ToolParam(
                            name = "block",
                            description =
                                    "Whether to wait for completion (default: true). Prefer"
                                            + " false for status checks to avoid blocking.",
                            required = false)
                    Boolean block,
            @ToolParam(
                            name = "timeout",
                            description =
                                    "Max wait time in milliseconds (default: 30000, max: 600000)",
                            required = false)
                    Long timeout) {

        if (taskId == null || taskId.isBlank()) {
            return ToolResultBlock.error("status: invalid_request\ntask_id is required");
        }

        String sessionId = runtimeContext != null ? runtimeContext.getSessionId() : null;
        BackgroundTask bgTask = taskRepository.getTask(runtimeContext, sessionId, taskId);
        if (bgTask == null) {
            return ToolResultBlock.error(
                    "status: not_found\ntask_id: "
                            + taskId
                            + "\n"
                            + "No task with this ID exists in the current session. This is not"
                            + " running; use task_list to reconcile the ID and report a tracking"
                            + " error if missing.");
        }

        bgTask.updateLastCheckedAt();

        boolean shouldBlock = block == null || block;
        long timeoutMs = timeout != null ? Math.max(0, Math.min(timeout, 600_000)) : 30_000;

        if (shouldBlock && !bgTask.isCompleted()) {
            // If the task has no local future (cross-node or post-restart), degrade gracefully
            // instead of blocking indefinitely on an incomplete synthetic future.
            if (bgTask.getTaskStatus() == TaskStatus.PENDING
                    || bgTask.getTaskStatus() == TaskStatus.RUNNING) {
                try {
                    bgTask.waitForCompletion(timeoutMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return ToolResultBlock.text("status: interrupted\ntask_id: " + taskId)
                            .withState(ToolResultState.INTERRUPTED);
                }
                // After waiting, if still not complete it may be running on another node
                if (!bgTask.isCompleted()) {
                    return ToolResultBlock.success(
                            "task_id: "
                                    + taskId
                                    + "\nstatus: running"
                                    + "\nnote: Task is running (possibly on another node)."
                                    + " Use task_output(block=false) to poll for completion.");
                }
            }
        }

        // If the caller successfully retrieved a terminal result, mark this task delivered so the
        // SubagentsMiddleware push path doesn't re-deliver the same payload on the next reasoning
        // round. Idempotent — if already delivered, this is a no-op. (Phase B-3.)
        if (bgTask.isCompleted() && bgTask.getTaskStatus().isTerminal()) {
            try {
                taskRepository.markDelivered(runtimeContext, sessionId, taskId);
            } catch (RuntimeException ignore) {
                // Marking is best-effort; failure just risks a redundant push, never wrong data.
            }
        }
        return ToolResultBlock.text(formatTaskDetail(bgTask)).withState(taskResultState(bgTask));
    }

    @Tool(
            name = "task_cancel",
            description =
                    "Cancel a running background task. Use to stop a task that is no longer"
                            + " needed. Has no effect on already-completed tasks.")
    public ToolResultBlock taskCancel(
            RuntimeContext runtimeContext,
            @ToolParam(name = "task_id", description = "The task_id to cancel") String taskId) {

        if (taskId == null || taskId.isBlank()) {
            return ToolResultBlock.error("status: invalid_request\ntask_id is required");
        }

        String sessionId = runtimeContext != null ? runtimeContext.getSessionId() : null;
        BackgroundTask bgTask = taskRepository.getTask(runtimeContext, sessionId, taskId);
        if (bgTask == null) {
            return ToolResultBlock.error("status: not_found\ntask_id: " + taskId);
        }

        TaskStatus currentStatus = bgTask.getTaskStatus();
        if (currentStatus.isTerminal()) {
            return ToolResultBlock.success(
                    "task_id: "
                            + taskId
                            + "\nstatus: "
                            + currentStatus.name().toLowerCase(Locale.ROOT)
                            + "\nnote: Task already in terminal state, cannot cancel.");
        }

        taskRepository.cancelTask(runtimeContext, sessionId, taskId);
        return ToolResultBlock.success(
                "task_id: " + taskId + "\nstatus: cancelled\nCancellation requested successfully.");
    }

    @Tool(
            name = "task_list",
            description =
                    "List all background tasks for the current session with their current statuses."
                        + " Reads from durable workspace storage — always accurate even after"
                        + " conversation compaction or node migration. Optionally filter by status"
                        + " (running, completed, failed, cancelled). Use this to recover task IDs"
                        + " and state after compaction.")
    public ToolResultBlock taskList(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "status_filter",
                            description =
                                    "Filter by status: running, completed, failed, cancelled, or"
                                            + " omit for all tasks",
                            required = false)
                    String statusFilter) {

        TaskStatus filter = parseStatusFilter(statusFilter);
        String sessionId = runtimeContext != null ? runtimeContext.getSessionId() : null;
        Collection<BackgroundTask> tasks =
                taskRepository.listTasks(runtimeContext, sessionId, filter);

        if (tasks.isEmpty()) {
            String filterDesc =
                    filter != null
                            ? " with status '" + filter.name().toLowerCase(Locale.ROOT) + "'"
                            : "";
            return ToolResultBlock.success("No background tasks tracked" + filterDesc + ".");
        }

        StringBuilder sb = new StringBuilder();
        sb.append(tasks.size()).append(" tracked task(s):\n");
        for (BackgroundTask task : tasks) {
            sb.append("- task_id: ").append(task.getTaskId());
            if (task.getAgentId() != null) {
                sb.append("  agent: ").append(task.getAgentId());
            }
            sb.append("  status: ").append(task.getTaskStatus().name().toLowerCase(Locale.ROOT));
            sb.append("  created: ").append(ISO_FORMATTER.format(task.getCreatedAt()));
            sb.append('\n');
        }
        return ToolResultBlock.success(sb.toString().trim());
    }

    private static TaskStatus parseStatusFilter(String filter) {
        if (filter == null || filter.isBlank() || "all".equalsIgnoreCase(filter.trim())) {
            return null;
        }
        try {
            return TaskStatus.valueOf(filter.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ToolResultState taskResultState(BackgroundTask task) {
        return switch (task.getTaskStatus()) {
            case FAILED -> ToolResultState.ERROR;
            case CANCELLED -> ToolResultState.INTERRUPTED;
            default -> ToolResultState.SUCCESS;
        };
    }

    private static String formatTaskDetail(BackgroundTask task) {
        StringBuilder sb = new StringBuilder();
        sb.append("task_id: ").append(task.getTaskId()).append('\n');
        if (task.getAgentId() != null) {
            sb.append("agent_id: ").append(task.getAgentId()).append('\n');
        }
        sb.append("status: ").append(task.getStatus()).append('\n');
        sb.append("created_at: ").append(ISO_FORMATTER.format(task.getCreatedAt())).append('\n');

        if (task.isCompleted() && task.getResult() != null) {
            sb.append("\nResult:\n").append(task.getResult());
        } else if (task.getError() != null) {
            Exception err = task.getError();
            sb.append("\nError:\n")
                    .append(Objects.toString(err.getMessage(), err.getClass().getSimpleName()));
            if (err.getCause() != null) {
                sb.append("\nCause: ").append(err.getCause().getMessage());
            }
        } else if (!task.isCompleted()) {
            sb.append("\nTask still running...");
        } else {
            sb.append("\nTask completed with no result.");
        }
        return sb.toString();
    }
}
