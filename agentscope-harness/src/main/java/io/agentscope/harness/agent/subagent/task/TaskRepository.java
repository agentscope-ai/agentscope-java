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
package io.agentscope.harness.agent.subagent.task;

import io.agentscope.core.agent.RuntimeContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Repository for managing background subagent tasks, scoped by session.
 *
 * <p>All operations are scoped to a {@code sessionId} so that tasks from different parent sessions
 * are isolated from one another. Implementations may ignore {@code sessionId} (in-memory stores)
 * or use it to partition durable storage (workspace-backed stores).
 *
 * <p>Every method accepts a {@link RuntimeContext}: implementations that persist task state through
 * a per-user namespaced filesystem must propagate {@code rc} so that writes from concurrent users
 * land in their respective namespaces.
 */
public interface TaskRepository {

    /** RuntimeContext flag for callers that retain execution ownership and collect results themselves. */
    String SUPPRESS_COMPLETION_CALLBACK = "harness.suppressTaskCompletionCallback";

    /** Task ID whose legacy completion callback should deliver its result without a wakeup. */
    String QUIET_COMPLETION_TASK_ID = "harness.quietCompletionTaskId";

    /**
     * Retrieve a background task by session and task ID, or {@code null} if not found.
     *
     * @param rc the current call's runtime context; may be {@link RuntimeContext#empty()}
     * @param sessionId the parent session scope
     * @param taskId unique task identifier
     */
    BackgroundTask getTask(RuntimeContext rc, String sessionId, String taskId);

    /**
     * Submit a new background task according to {@link TaskRunSpec}.
     *
     * <p>Implementations should capture {@code rc} so that the background execution thread can
     * persist task state under the originating user's namespace.
     *
     * @param rc the current call's runtime context; may be {@link RuntimeContext#empty()}
     * @param taskId unique identifier for the task
     * @param subAgentId the subagent type executing this task
     * @param sessionId the parent session scope
     * @param spec local supplier execution or remote HTTP task protocol
     * @return the created background task
     */
    BackgroundTask putTask(
            RuntimeContext rc,
            String taskId,
            String subAgentId,
            String sessionId,
            TaskRunSpec spec);

    /**
     * List all tracked tasks for the given session, optionally filtered by status.
     *
     * @param rc the current call's runtime context; may be {@link RuntimeContext#empty()}
     * @param sessionId the parent session scope
     * @param filter if non-null, only return tasks with this status; null returns all tasks
     */
    Collection<BackgroundTask> listTasks(RuntimeContext rc, String sessionId, TaskStatus filter);

    /**
     * Cancel a running task by session and task ID.
     *
     * @param rc the current call's runtime context; may be {@link RuntimeContext#empty()}
     * @return true if the task was found and cancellation was attempted
     */
    boolean cancelTask(RuntimeContext rc, String sessionId, String taskId);

    // ------------------------------------------------------------------------
    // Phase B-3 — push delivery API.
    //
    // Implementations that persist {@link TaskRecord} should override the three methods below to
    // surface "terminal-but-not-yet-delivered" tasks to the parent agent's reasoning loop. The
    // default no-op implementations preserve pull-only semantics for in-memory repositories
    // where the parent process and any task callers share the same JVM and can rely on direct
    // future completion instead.
    // ------------------------------------------------------------------------

    /**
     * Returns terminal-state tasks for the given session whose completions have not yet been
     * pushed back to the parent agent.
     *
     * <p>Implementations should order the result deterministically (typically by completion time
     * ascending) so the parent agent sees deliveries in the order they actually happened.
     *
     * <p>Default returns an empty list — in-memory repositories do not currently support push.
     */
    default List<TaskDelivery> findPendingDeliveries(RuntimeContext rc, String sessionId) {
        return List.of();
    }

    /**
     * Stamps the given task as delivered so it does not get pushed again. Idempotent: calling
     * twice has no effect after the first call.
     *
     * <p>Default is a no-op.
     */
    default void markDelivered(RuntimeContext rc, String sessionId, String taskId) {
        // no-op
    }

    /**
     * Whether the given task has already been delivered to the parent agent. Used by
     * {@link io.agentscope.harness.agent.middleware.SubagentsMiddleware#buildTaskSummary} to omit
     * already-delivered terminal tasks from the SYSTEM-prompt summary.
     *
     * <p>Default returns {@code false}.
     */
    default boolean isDelivered(RuntimeContext rc, String sessionId, String taskId) {
        return false;
    }

    /**
     * Returns the session's tasks paired with their delivery status for summary rendering.
     *
     * <p>Rendering the summary through this method lets a storage-backed repository derive the
     * task list and delivery flags from a single consistent snapshot instead of re-reading the
     * backing store once per task via {@link #isDelivered}. The snapshot is not cached: the next
     * call reads the latest state.
     *
     * <p>The default implementation preserves the per-task behaviour for repositories without a
     * bulk read.
     *
     * @param rc the current call's runtime context; may be {@link RuntimeContext#empty()}
     * @param sessionId the parent session scope
     */
    default List<TaskSummaryEntry> listTaskSummary(RuntimeContext rc, String sessionId) {
        Collection<BackgroundTask> tasks = listTasks(rc, sessionId, null);
        List<TaskSummaryEntry> entries = new ArrayList<>(tasks.size());
        for (BackgroundTask task : tasks) {
            entries.add(new TaskSummaryEntry(task, isDelivered(rc, sessionId, task.getTaskId())));
        }
        return entries;
    }

    /** A task paired with whether its result has already been delivered to the parent agent. */
    record TaskSummaryEntry(BackgroundTask task, boolean delivered) {}

    /**
     * Registers a callback invoked when any task reaches a terminal state (COMPLETED, FAILED, or
     * CANCELLED). Used by {@link io.agentscope.harness.agent.middleware.SubagentsMiddleware} to
     * push results to the session inbox and enqueue a wakeup signal. The {@code result} argument is
     * {@code null} for failed and cancelled tasks. Use {@link TaskSettledCallback} to also receive
     * the terminal status, the error and the task's wakeup policy.
     *
     * <p>Through {@link TaskSettledCallback}, {@code status} is always the status on record. When
     * a completed task's terminal state cannot be persisted, the callback reports the non-terminal
     * status on record together with the result, so the in-memory result is not lost.
     *
     * <p>Callers retaining execution ownership can set {@link #SUPPRESS_COMPLETION_CALLBACK}
     * in their RuntimeContext to suppress inbox/wakeup callbacks while preserving durable results.
     * Implementations supporting this callback should honor the flag.
     * <p>Default is a no-op. Implementations that support push delivery should override.
     */
    default void setCompletionCallback(TaskCompletionCallback callback) {
        // no-op
    }

    /** Shuts down background executors owned by this repository. Default is a no-op. */
    default void shutdown() {
        // no-op
    }

    /** Callback for completed or failed tasks; {@code result} is null on failure. */
    @FunctionalInterface
    interface TaskCompletionCallback {
        void onCompleted(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                String result);

        /** Receives the task's optional wakeup policy when the repository supports it. */
        default void onCompleted(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                String result,
                Boolean wakeOnCompletion) {
            onCompleted(rc, taskId, subAgentId, sessionId, result);
        }

        /**
         * Receives the terminal status and error while forwarding the wakeup policy; repositories
         * that only distinguish completion keep their wakeup-aware route.
         */
        default void onSettled(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                TaskStatus status,
                String result,
                String errorMessage,
                Boolean wakeOnCompletion) {
            onCompleted(rc, taskId, subAgentId, sessionId, result, wakeOnCompletion);
        }
    }

    /** A callback whose inbox delivery and wakeup can be controlled independently. */
    @FunctionalInterface
    interface WakeupAwareTaskCompletionCallback extends TaskCompletionCallback {
        @Override
        default void onCompleted(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                String result) {
            Boolean requested =
                    rc != null && taskId != null && taskId.equals(rc.get(QUIET_COMPLETION_TASK_ID))
                            ? Boolean.FALSE
                            : null;
            onCompleted(rc, taskId, subAgentId, sessionId, result, requested);
        }

        @Override
        void onCompleted(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                String result,
                Boolean wakeOnCompletion);
    }

    /** Terminal callback; register through {@link TaskRepository#setCompletionCallback}. */
    @FunctionalInterface
    interface TaskSettledCallback extends WakeupAwareTaskCompletionCallback {
        @Override
        void onSettled(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                TaskStatus status,
                String result,
                String errorMessage,
                Boolean wakeOnCompletion);

        /** Legacy repositories only distinguish failures by a null result and provide no error. */
        @Override
        default void onCompleted(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                String result,
                Boolean wakeOnCompletion) {
            onSettled(
                    rc,
                    taskId,
                    subAgentId,
                    sessionId,
                    result != null ? TaskStatus.COMPLETED : TaskStatus.FAILED,
                    result,
                    null,
                    wakeOnCompletion);
        }
    }
}
