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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.TaskContextProjection;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.TodoTools.TodoItem;
import io.agentscope.core.util.JsonUtils;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TaskToolsTest {

    private final TaskTools taskTools = new TaskTools();
    private final TodoTools todoTools = new TodoTools();

    @Test
    void createAssignsSequentialIdsAndDefaultsToPending() {
        AgentState state = AgentState.builder().build();

        String out1 =
                assertText(
                        taskTools.taskCreate("Design API", "Draft endpoints", null, state),
                        ToolResultState.SUCCESS);
        String out2 =
                assertText(
                        taskTools.taskCreate(
                                "Implement API",
                                "Write handlers",
                                Map.of("priority", "high"),
                                state),
                        ToolResultState.SUCCESS);

        assertEquals("Task (id=1) created successfully: Design API", out1);
        assertEquals("Task (id=2) created successfully: Implement API", out2);
        assertEquals(2, state.getTasksContext().getRevision());

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(2, tasks.size());
        assertEquals("1", tasks.get(0).getId());
        assertEquals(Task.State.PENDING, tasks.get(0).getState());
        assertEquals(Map.of(), tasks.get(0).getMetadata());
        assertEquals("2", tasks.get(1).getId());
        assertEquals(Map.of("priority", "high"), tasks.get(1).getMetadata());
    }

    @Test
    void createHandlesLongMaxValueIdWithoutOverflow() {
        Task maxTask =
                Task.builder()
                        .id(String.valueOf(Long.MAX_VALUE))
                        .subject("Max ID task")
                        .description("Large ID")
                        .build();
        Task minTask =
                Task.builder()
                        .id(String.valueOf(Long.MIN_VALUE))
                        .subject("Min ID task")
                        .description("Negative ID")
                        .build();
        AgentState state =
                AgentState.builder()
                        .tasksContext(new TaskContextState(List.of(maxTask, minTask)))
                        .build();

        assertText(
                taskTools.taskCreate("Next task", "Should not overflow", null, state),
                ToolResultState.SUCCESS);

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(3, tasks.size());
        assertEquals("9223372036854775808", tasks.get(2).getId());
    }

    @Test
    void deleteWithInvalidCompanionArgumentsFailsWithoutDeleting() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        long revBefore = state.getTasksContext().getRevision();

        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate(
                                "1", null, null, "deleted", null, null, List.of("999"), null, state)
                        .getState());
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate("1", "   ", null, "deleted", null, null, null, null, state)
                        .getState());

        assertEquals(revBefore, state.getTasksContext().getRevision());
        assertNotNull(findTask(state, "1"));
    }

    @Test
    void createIgnoresNonNumericLegacyIdsWhenComputingNextId() {
        AgentState state = AgentState.builder().build();
        todoTools.write(List.of(new TodoItem("Legacy UUID task", "pending", null)), state);
        String legacyId = state.getTasksContext().getTasks().get(0).getId();
        assertFalse(legacyId.matches("\\d+"));

        assertText(
                taskTools.taskCreate("Granular task", "Details", null, state),
                ToolResultState.SUCCESS);

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(2, tasks.size());
        assertEquals(legacyId, tasks.get(0).getId());
        assertEquals("1", tasks.get(1).getId());
    }

    @Test
    void createValidationErrorsDoNotMutateState() {
        AgentState state = AgentState.builder().build();
        assertEquals(ToolResultState.ERROR, taskTools.taskCreate("S", "D", null, null).getState());
        assertEquals(
                ToolResultState.ERROR, taskTools.taskCreate("   ", "D", null, state).getState());
        assertEquals(
                ToolResultState.ERROR, taskTools.taskCreate("S", null, null, state).getState());

        Map<String, Object> nullKeyMap = new HashMap<>();
        nullKeyMap.put(null, "v");
        assertEquals(
                ToolResultState.ERROR,
                taskTools.taskCreate("S", "D", nullKeyMap, state).getState());

        assertEquals(0, state.getTasksContext().getRevision());
        assertTrue(state.getTasksContext().getTasks().isEmpty());
    }

    @Test
    void getReturnsFullTaskDetailsAndErrorsOnMissing() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task A", "First step", null, state);
        taskTools.taskCreate("Task B", "Second step", Map.of("area", "core"), state);
        taskTools.taskCreate("Task C", "Third step", null, state);
        taskTools.taskUpdate(
                "2", null, null, "in_progress", "alice", null, List.of("3"), List.of("1"), state);

        String details = assertText(taskTools.taskGet("2", state), ToolResultState.SUCCESS);
        assertTrue(details.contains("Task (id=2): Task B"));
        assertTrue(details.contains("Status: in_progress"));
        assertTrue(details.contains("Description: Second step"));
        assertTrue(details.contains("Owner: alice"));
        assertTrue(details.contains("Blocked by: #1"));
        assertTrue(details.contains("Blocks: #3"));
        assertTrue(details.contains("Metadata: {area=core}"));

        String missing = assertText(taskTools.taskGet("999", state), ToolResultState.ERROR);
        assertTrue(missing.contains("Task not found"));
    }

    @Test
    void listSupportsSummaryFormattingAndOptionalStatusFilter() {
        AgentState state = AgentState.builder().build();
        assertEquals(
                "No tasks available.",
                assertText(taskTools.taskList(null, state), ToolResultState.SUCCESS));

        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);
        taskTools.taskCreate("Task 3", "D3", null, state);
        taskTools.taskUpdate("1", null, null, "completed", "alice", null, null, null, state);
        taskTools.taskUpdate(
                "2", null, null, "in_progress", "bob", null, List.of("3"), null, state);

        String all = assertText(taskTools.taskList(null, state), ToolResultState.SUCCESS);
        assertEquals(
                "1 [completed] Task 1(alice)\n"
                        + "2 [in_progress] Task 2(bob)\n"
                        + "3 [pending] Task 3[blocked by 2]",
                all);

        assertEquals(
                "3 [pending] Task 3[blocked by 2]",
                assertText(taskTools.taskList("pending", state), ToolResultState.SUCCESS));
        assertEquals(
                "2 [in_progress] Task 2(bob)",
                assertText(taskTools.taskList("IN_PROGRESS", state), ToolResultState.SUCCESS));
        assertEquals(
                "1 [completed] Task 1(alice)",
                assertText(taskTools.taskList("completed", state), ToolResultState.SUCCESS));

        String invalid = assertText(taskTools.taskList("unknown", state), ToolResultState.ERROR);
        assertTrue(invalid.contains("Invalid status filter"));
    }

    @Test
    void updateSubjectDescriptionOwnerClearingNoOpAndErrorPaths() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Initial", "Old description", null, state);

        // Update description and assign owner, then clear owner with blank string.
        assertText(
                taskTools.taskUpdate(
                        "1", "Renamed", "New description", null, "alice", null, null, null, state),
                ToolResultState.SUCCESS);
        Task updated = findTask(state, "1");
        assertEquals("Renamed", updated.getSubject());
        assertEquals("New description", updated.getDescription());
        assertEquals("alice", updated.getOwner());

        assertText(
                taskTools.taskUpdate("1", null, null, null, "   ", null, null, null, state),
                ToolResultState.SUCCESS);
        assertNull(findTask(state, "1").getOwner());

        // No-op update does not bump revision.
        long revBeforeNoOp = state.getTasksContext().getRevision();
        String noOpOut =
                assertText(
                        taskTools.taskUpdate("1", null, null, null, null, null, null, null, state),
                        ToolResultState.SUCCESS);
        assertTrue(noOpOut.contains("No updates were made"));
        assertEquals(revBeforeNoOp, state.getTasksContext().getRevision());

        // Error paths leave state and revision untouched.
        assertTrue(
                assertText(
                                taskTools.taskUpdate(
                                        "999", "X", null, null, null, null, null, null, state),
                                ToolResultState.ERROR)
                        .contains("TaskNotFoundError"));
        assertTrue(
                assertText(
                                taskTools.taskUpdate(
                                        "1", null, null, "bogus", null, null, null, null, state),
                                ToolResultState.ERROR)
                        .contains("Invalid status"));
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate("1", "   ", null, null, null, null, null, null, state)
                        .getState());
        assertEquals(revBeforeNoOp, state.getTasksContext().getRevision());
    }

    @Test
    void updateEnforcesSingleInProgressInvariant() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);

        assertText(
                taskTools.taskUpdate("1", null, null, "in_progress", null, null, null, null, state),
                ToolResultState.SUCCESS);

        long revBefore = state.getTasksContext().getRevision();
        String err =
                assertText(
                        taskTools.taskUpdate(
                                "2", null, null, "in_progress", null, null, null, null, state),
                        ToolResultState.ERROR);
        assertTrue(err.contains("At most one task may be in_progress"));
        assertEquals(revBefore, state.getTasksContext().getRevision());
        assertEquals(Task.State.PENDING, findTask(state, "2").getState());

        // Re-updating the same already in_progress task is allowed.
        assertText(
                taskTools.taskUpdate(
                        "1", "Task 1 refined", null, "in_progress", null, null, null, null, state),
                ToolResultState.SUCCESS);

        // Once task 1 completes, task 2 can become in_progress.
        assertText(
                taskTools.taskUpdate("1", null, null, "completed", null, null, null, null, state),
                ToolResultState.SUCCESS);
        assertText(
                taskTools.taskUpdate("2", null, null, "in_progress", null, null, null, null, state),
                ToolResultState.SUCCESS);
        assertEquals(Task.State.IN_PROGRESS, findTask(state, "2").getState());
    }

    @Test
    void updateMergesMetadataAndDeletesNullKeys() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", Map.of("a", 1, "b", "keep"), state);

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("a", null);
        patch.put("c", "added");
        assertText(
                taskTools.taskUpdate("1", null, null, null, null, patch, null, null, state),
                ToolResultState.SUCCESS);

        Map<String, Object> meta = findTask(state, "1").getMetadata();
        assertEquals(Map.of("b", "keep", "c", "added"), meta);
        assertFalse(meta.containsKey("a"));

        // Deleting the remaining keys leaves empty metadata.
        Map<String, Object> clear = new HashMap<>();
        clear.put("b", null);
        clear.put("c", null);
        assertText(
                taskTools.taskUpdate("1", null, null, null, null, clear, null, null, state),
                ToolResultState.SUCCESS);
        assertEquals(Map.of(), findTask(state, "1").getMetadata());
    }

    @Test
    void updateManagesBidirectionalDependenciesAndValidatesTargets() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);
        taskTools.taskCreate("Task 3", "D3", null, state);

        // Invalid target ID and self-dependency are rejected without mutating state.
        long revBefore = state.getTasksContext().getRevision();
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate("1", null, null, null, null, null, List.of("999"), null, state)
                        .getState());
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate("1", null, null, null, null, null, null, List.of("1"), state)
                        .getState());
        assertEquals(revBefore, state.getTasksContext().getRevision());

        // Add blocks with duplicates: deduplicated and mirrored on dependents.
        assertText(
                taskTools.taskUpdate(
                        "1", null, null, null, null, null, List.of("2", "2", "3"), null, state),
                ToolResultState.SUCCESS);
        assertEquals(List.of("2", "3"), findTask(state, "1").getBlocks());
        assertEquals(List.of("1"), findTask(state, "2").getBlockedBy());
        assertEquals(List.of("1"), findTask(state, "3").getBlockedBy());

        // Add blocked_by on task 3 for task 2 (and duplicate task 1).
        assertText(
                taskTools.taskUpdate(
                        "3", null, null, null, null, null, null, List.of("1", "2", "2"), state),
                ToolResultState.SUCCESS);
        assertEquals(List.of("1", "2"), findTask(state, "3").getBlockedBy());
        assertEquals(List.of("3"), findTask(state, "2").getBlocks());
    }

    @Test
    void reopeningCompletedTaskRestoresReverseBlockedByInTaskUpdateAndTodoWrite() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task A", "DA", null, state);
        taskTools.taskCreate("Task B", "DB", null, state);

        taskTools.taskUpdate("1", null, null, null, null, null, List.of("2"), null, state);
        taskTools.taskUpdate("1", null, null, "completed", null, null, null, null, state);
        assertEquals(List.of("2"), findTask(state, "1").getBlocks());
        assertEquals(List.of(), findTask(state, "2").getBlockedBy());

        // Status-only reopen via TaskUpdate (without add_blocks) restores reverse blockedBy.
        taskTools.taskUpdate("1", null, null, "pending", null, null, null, null, state);
        assertEquals(List.of("2"), findTask(state, "1").getBlocks());
        assertEquals(List.of("1"), findTask(state, "2").getBlockedBy());

        // Complete via todo_write -> unblocks Task B; reopen via todo_write -> restores blockedBy.
        todoTools.write(
                List.of(
                        new TodoItem("Task A", "completed", null),
                        new TodoItem("Task B", "pending", null)),
                state);
        assertEquals(List.of(), findTask(state, "2").getBlockedBy());

        todoTools.write(
                List.of(
                        new TodoItem("Task A", "in_progress", null),
                        new TodoItem("Task B", "pending", null)),
                state);
        assertEquals(List.of("2"), findTask(state, "1").getBlocks());
        assertEquals(List.of("1"), findTask(state, "2").getBlockedBy());
    }

    @Test
    void legacyDuplicateTaskIdRejectedWithoutBypassingSingleInProgress() {
        // Simulate legacy persisted AgentState with duplicate IDs produced by older TodoTools.
        Task dup1 =
                Task.builder()
                        .id("dup-1")
                        .subject("A")
                        .description("first")
                        .state(Task.State.IN_PROGRESS)
                        .build();
        Task dup2 =
                Task.builder()
                        .id("dup-1")
                        .subject("A")
                        .description("second")
                        .state(Task.State.PENDING)
                        .build();
        Task other =
                Task.builder()
                        .id("3")
                        .subject("Other")
                        .description("other")
                        .state(Task.State.PENDING)
                        .build();
        AgentState legacy =
                AgentState.builder()
                        .tasksContext(new TaskContextState(List.of(dup1, dup2, other)))
                        .build();
        AgentState restored =
                JsonUtils.getJsonCodec()
                        .fromJson(JsonUtils.getJsonCodec().toJson(legacy), AgentState.class);
        long revBefore = restored.getTasksContext().getRevision();

        // Reading, updating, or deleting the ambiguous duplicate ID is rejected cleanly.
        assertTrue(
                assertText(taskTools.taskGet("dup-1", restored), ToolResultState.ERROR)
                        .contains("Ambiguous duplicate task ID"));
        assertTrue(
                assertText(
                                taskTools.taskUpdate(
                                        "dup-1",
                                        null,
                                        null,
                                        "in_progress",
                                        "dev",
                                        null,
                                        null,
                                        null,
                                        restored),
                                ToolResultState.ERROR)
                        .contains("Ambiguous duplicate task ID"));
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate(
                                "dup-1", null, null, "deleted", null, null, null, null, restored)
                        .getState());
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate(
                                "3", null, null, null, null, null, List.of("dup-1"), null, restored)
                        .getState());

        assertEquals(revBefore, restored.getTasksContext().getRevision());
        long inProgressCount =
                restored.getTasksContext().getTasks().stream()
                        .filter(t -> t.getState() == Task.State.IN_PROGRESS)
                        .count();
        assertEquals(1, inProgressCount);
    }

    @Test
    void completedTaskCannotReblockDependentsViaAddBlocksOrAddBlockedBy() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);
        taskTools.taskCreate("Task 3", "D3", null, state);

        taskTools.taskUpdate("1", null, null, null, null, null, List.of("2"), null, state);
        taskTools.taskUpdate("1", null, null, "completed", null, null, null, null, state);
        assertEquals(List.of(), findTask(state, "2").getBlockedBy());

        // Re-adding add_blocks on an already completed task must not re-block Task 2.
        taskTools.taskUpdate("1", null, null, null, null, null, List.of("2"), null, state);
        assertEquals(List.of(), findTask(state, "2").getBlockedBy());

        // Adding add_blocked_by pointing to an already completed task must not block Task 3.
        taskTools.taskUpdate("3", null, null, null, null, null, null, List.of("1"), state);
        assertEquals(List.of(), findTask(state, "3").getBlockedBy());

        // Reopening Task 1 to pending while adding add_blocks in the same call does block Task 2.
        taskTools.taskUpdate("1", null, null, "pending", null, null, List.of("2"), null, state);
        assertEquals(List.of("1"), findTask(state, "2").getBlockedBy());
    }

    @Test
    void todoWritePreservesDistinctDuplicateSubjectTasksWithoutIdCollision() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("A", "first", null, state);
        taskTools.taskCreate("A", "second", null, state);
        taskTools.taskUpdate("1", null, null, null, "alice", null, null, null, state);
        taskTools.taskUpdate("2", null, null, null, "bob", null, null, null, state);

        ToolResultBlock res =
                todoTools.write(
                        List.of(
                                new TodoItem("A", "pending", null),
                                new TodoItem("A", "pending", null),
                                new TodoItem("A", "pending", null)),
                        state);
        assertEquals(ToolResultState.SUCCESS, res.getState());

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(3, tasks.size());
        assertEquals("1", tasks.get(0).getId());
        assertEquals("first", tasks.get(0).getDescription());
        assertEquals("alice", tasks.get(0).getOwner());
        assertEquals("2", tasks.get(1).getId());
        assertEquals("second", tasks.get(1).getDescription());
        assertEquals("bob", tasks.get(1).getOwner());
        // Third duplicate gets a fresh distinct ID instead of colliding with "1" or "2".
        assertFalse(tasks.get(2).getId().equals("1"));
        assertFalse(tasks.get(2).getId().equals("2"));

        // Updating ID "1" updates only ID "1" and stays consistent across TaskGet and TaskList.
        taskTools.taskUpdate("1", null, null, "in_progress", null, null, null, null, state);
        assertTrue(
                assertText(taskTools.taskGet("1", state), ToolResultState.SUCCESS)
                        .contains("Status: in_progress"));
        assertTrue(
                assertText(taskTools.taskGet("2", state), ToolResultState.SUCCESS)
                        .contains("Status: pending"));
    }

    @Test
    void updateAcceptsImmutableMapOfMetadata() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);

        assertText(
                taskTools.taskUpdate(
                        "1", null, null, null, null, Map.of("priority", "high"), null, null, state),
                ToolResultState.SUCCESS);
        assertEquals(Map.of("priority", "high"), findTask(state, "1").getMetadata());

        Map<String, Object> nullKeyMap = new HashMap<>();
        nullKeyMap.put(null, "bad");
        assertEquals(
                ToolResultState.ERROR,
                taskTools
                        .taskUpdate("1", null, null, null, null, nullKeyMap, null, null, state)
                        .getState());
    }

    @Test
    void completingTaskRemovesDuplicateBlockerReferencesFromLegacyState() {
        Task blocker =
                Task.builder()
                        .id("1")
                        .subject("Blocker")
                        .description("Upstream")
                        .blocks(List.of("2", "2"))
                        .build();
        Task dependent =
                Task.builder()
                        .id("2")
                        .subject("Dependent")
                        .description("Downstream")
                        .blockedBy(List.of("1", "1"))
                        .build();
        AgentState state =
                AgentState.builder()
                        .tasksContext(new TaskContextState(List.of(blocker, dependent)))
                        .build();

        assertText(
                taskTools.taskUpdate("1", null, null, "completed", null, null, null, null, state),
                ToolResultState.SUCCESS);
        assertEquals(List.of(), findTask(state, "2").getBlockedBy());
    }

    @Test
    void completingTaskAutoUnblocksDependents() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);
        taskTools.taskCreate("Task 3", "D3", null, state);

        // Task 3 is blocked by both 1 and 2; Task 2 is blocked by 1.
        taskTools.taskUpdate("1", null, null, null, null, null, List.of("2", "3"), null, state);
        taskTools.taskUpdate("2", null, null, null, null, null, List.of("3"), null, state);

        String out =
                assertText(
                        taskTools.taskUpdate(
                                "1", null, null, "completed", null, null, null, null, state),
                        ToolResultState.SUCCESS);
        assertTrue(out.contains("Task completed. Call TaskList"));

        assertEquals(List.of(), findTask(state, "2").getBlockedBy());
        assertEquals(List.of("2"), findTask(state, "3").getBlockedBy());

        // Completing task 2 unblocks task 3 completely.
        taskTools.taskUpdate("2", null, null, "completed", null, null, null, null, state);
        assertEquals(List.of(), findTask(state, "3").getBlockedBy());
    }

    @Test
    void deletingTaskCascadeCleansBlocksAndBlockedBy() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "D1", null, state);
        taskTools.taskCreate("Task 2", "D2", null, state);
        taskTools.taskCreate("Task 3", "D3", null, state);

        taskTools.taskUpdate("1", null, null, null, null, null, List.of("2"), null, state);
        taskTools.taskUpdate("2", null, null, null, null, null, List.of("3"), null, state);

        String out =
                assertText(
                        taskTools.taskUpdate(
                                "2", null, null, "deleted", null, null, null, null, state),
                        ToolResultState.SUCCESS);
        assertEquals("Task (id=2) has been deleted.", out);

        assertEquals(2, state.getTasksContext().getTasks().size());
        assertNull(findTask(state, "2"));
        assertEquals(List.of(), findTask(state, "1").getBlocks());
        assertEquals(List.of(), findTask(state, "3").getBlockedBy());
    }

    @Test
    void interoperatesWithTodoWritePreservingMetadataOwnerDependenciesAndRevisions() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Step A", "Detailed A", Map.of("ticket", "AS-1"), state);
        taskTools.taskCreate("Step B", "Detailed B", null, state);
        taskTools.taskUpdate(
                "1", null, null, "in_progress", "agent-1", null, List.of("2"), null, state);
        long revAfterGranular = state.getTasksContext().getRevision();
        assertEquals(3, revAfterGranular);

        // todo_write completes Step A and keeps Step B.
        ToolResultBlock todoResult =
                todoTools.write(
                        List.of(
                                new TodoItem("Step A", "completed", "high"),
                                new TodoItem("Step B", "in_progress", null)),
                        state);
        assertEquals(ToolResultState.SUCCESS, todoResult.getState());
        assertEquals(revAfterGranular + 1, state.getTasksContext().getRevision());

        Task stepA = findTask(state, "1");
        Task stepB = findTask(state, "2");
        assertNotNull(stepA);
        assertNotNull(stepB);
        assertEquals("Detailed A", stepA.getDescription());
        assertEquals("agent-1", stepA.getOwner());
        assertEquals("AS-1", stepA.getMetadata().get("ticket"));
        assertEquals("high", stepA.getMetadata().get("priority"));
        assertEquals(Task.State.COMPLETED, stepA.getState());
        // Step A completed during todo_write, so Step B is unblocked.
        assertEquals(List.of(), stepB.getBlockedBy());
        assertEquals(Task.State.IN_PROGRESS, stepB.getState());

        // Subsequent granular update continues seamlessly and bumps revision.
        taskTools.taskUpdate("2", null, null, "completed", "agent-2", null, null, null, state);
        assertEquals(revAfterGranular + 2, state.getTasksContext().getRevision());
        assertEquals("agent-2", findTask(state, "2").getOwner());
    }

    @Test
    void taskToolsMutationInvalidatesTodoWriteReceiptInProjection() {
        AgentState state = AgentState.builder().build();
        List<TodoItem> initial = List.of(new TodoItem("Step 1", "in_progress", null));
        ToolResultBlock receipt = todoTools.write(initial, state);

        List<Msg> history =
                List.of(
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .content(
                                        ToolUseBlock.builder()
                                                .id("call-todo-1")
                                                .name("todo_write")
                                                .input(Map.of("todos", initial))
                                                .build())
                                .build(),
                        Msg.builder()
                                .role(MsgRole.TOOL)
                                .content(
                                        ToolResultBlock.builder()
                                                .id("call-todo-1")
                                                .name("todo_write")
                                                .output(receipt.getOutput())
                                                .metadata(receipt.getMetadata())
                                                .state(receipt.getState())
                                                .build())
                                .build());

        // While todo_write receipt matches revision 1, projection omits redundant <TASK_STATE>.
        List<Msg> beforeMutation =
                TaskContextProjection.project(history, state.getTasksContext(), false);
        assertEquals(history.size(), beforeMutation.size());

        // Granular TaskCreate advances revision, invalidating the stale todo_write receipt so
        // TaskContextProjection emits an up-to-date <TASK_STATE> containing the new task.
        taskTools.taskCreate("Step 2", "Follow-up step", null, state);
        List<Msg> afterMutation =
                TaskContextProjection.project(history, state.getTasksContext(), false);
        assertEquals(history.size() + 1, afterMutation.size());
        String projected = afterMutation.get(afterMutation.size() - 1).getTextContent();
        assertTrue(projected.contains("<TASK_STATE revision=\"2\">"));
        assertTrue(projected.contains("Step 2"));
    }

    @Test
    void jsonPersistenceRoundTripPreservesAllTaskFields() {
        AgentState state = AgentState.builder().build();
        taskTools.taskCreate("Task 1", "First", Map.of("env", "prod"), state);
        taskTools.taskCreate("Task 2", "Second", null, state);
        taskTools.taskUpdate(
                "1", null, null, "in_progress", "worker-1", null, List.of("2"), null, state);

        String json = JsonUtils.getJsonCodec().toJson(state);
        AgentState restored = JsonUtils.getJsonCodec().fromJson(json, AgentState.class);

        assertEquals(state.getTasksContext(), restored.getTasksContext());
        assertEquals("worker-1", findTask(restored, "1").getOwner());
        assertEquals(List.of("2"), findTask(restored, "1").getBlocks());
        assertEquals(List.of("1"), findTask(restored, "2").getBlockedBy());
        assertEquals(Map.of("env", "prod"), findTask(restored, "1").getMetadata());

        // Completing Task 1 on restored state unblocks Task 2.
        taskTools.taskUpdate("1", null, null, "completed", null, null, null, null, restored);
        assertEquals(List.of(), findTask(restored, "2").getBlockedBy());
    }

    @Test
    void toolkitEndToEndRegistrationSchemaAndExecution() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new TaskTools());

        ToolBase createTool = (ToolBase) toolkit.getTool("TaskCreate");
        ToolBase getTool = (ToolBase) toolkit.getTool("TaskGet");
        ToolBase listTool = (ToolBase) toolkit.getTool("TaskList");
        ToolBase updateTool = (ToolBase) toolkit.getTool("TaskUpdate");
        assertNotNull(createTool);
        assertNotNull(getTool);
        assertNotNull(listTool);
        assertNotNull(updateTool);

        assertFalse(createTool.isReadOnly());
        assertFalse(createTool.isConcurrencySafe());
        assertTrue(getTool.isReadOnly());
        assertTrue(getTool.isConcurrencySafe());
        assertTrue(listTool.isReadOnly());
        assertTrue(listTool.isConcurrencySafe());
        assertFalse(updateTool.isReadOnly());
        assertFalse(updateTool.isConcurrencySafe());

        // Verify AgentState is excluded from all model-visible schemas.
        for (String name : List.of("TaskCreate", "TaskGet", "TaskList", "TaskUpdate")) {
            var schema =
                    toolkit.getToolSchemas().stream()
                            .filter(s -> s.getName().equals(name))
                            .findFirst()
                            .orElseThrow();
            Map<?, ?> props = (Map<?, ?>) schema.getParameters().get("properties");
            assertFalse(props.containsKey("state"), name + " must not expose AgentState");
        }

        AgentState state = AgentState.builder().build();
        RuntimeContext ctx = RuntimeContext.builder().agentState(state).build();

        ToolResultBlock createRes =
                callViaToolkit(
                        toolkit,
                        ctx,
                        "TaskCreate",
                        Map.of(
                                "subject",
                                "Ship feature",
                                "description",
                                "Implement and verify",
                                "metadata",
                                Map.of("k1", "v1", "k2", "v2")));
        assertEquals(ToolResultState.SUCCESS, createRes.getState());

        Map<String, Object> updateInput = new LinkedHashMap<>();
        updateInput.put("task_id", "1");
        updateInput.put("owner", "dev-1");
        updateInput.put("status", "in_progress");
        updateInput.put("metadata", Collections.singletonMap("k1", null));
        ToolResultBlock updateRes = callViaToolkit(toolkit, ctx, "TaskUpdate", updateInput);
        assertEquals(ToolResultState.SUCCESS, updateRes.getState());

        ToolResultBlock getRes = callViaToolkit(toolkit, ctx, "TaskGet", Map.of("task_id", "1"));
        String getText = assertText(getRes, ToolResultState.SUCCESS);
        assertTrue(getText.contains("Owner: dev-1"));
        assertTrue(getText.contains("Metadata: {k2=v2}"));
        assertFalse(getText.contains("k1"));

        ToolResultBlock listRes =
                callViaToolkit(toolkit, ctx, "TaskList", Map.of("status", "in_progress"));
        assertEquals(
                "1 [in_progress] Ship feature(dev-1)",
                assertText(listRes, ToolResultState.SUCCESS));
    }

    private static ToolResultBlock callViaToolkit(
            Toolkit toolkit, RuntimeContext ctx, String toolName, Map<String, Object> input) {
        ToolUseBlock use =
                ToolUseBlock.builder().id("call-" + toolName).name(toolName).input(input).build();
        return toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(use)
                                .input(input)
                                .runtimeContext(ctx)
                                .build())
                .block();
    }

    private static Task findTask(AgentState state, String id) {
        return state.getTasksContext().getTasks().stream()
                .filter(t -> id.equals(t.getId()))
                .findFirst()
                .orElse(null);
    }

    private static String assertText(ToolResultBlock result, ToolResultState expected) {
        assertEquals(expected, result.getState());
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
