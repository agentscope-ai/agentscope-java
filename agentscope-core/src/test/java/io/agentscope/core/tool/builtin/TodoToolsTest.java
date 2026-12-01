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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.state.TaskRequirement;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.TodoTools.TodoItem;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TodoToolsTest {
    @Test
    void modelToolOnlyProposesAndSchemaHasNoConfirmationFields() {
        var state = AgentState.builder().build();
        var result =
                new RequirementTools()
                        .proposeRequirement(
                                TaskRequirement.Kind.CONSTRAINT,
                                "No deployment",
                                "message:1",
                                state);
        assertFalse(result.getState() == ToolResultState.ERROR);
        assertEquals(
                TaskRequirement.Status.CANDIDATE,
                state.getTasksContext().getRequirements().get(0).status());
        var toolkit = new Toolkit();
        toolkit.registerTool(new RequirementTools());
        var schema =
                toolkit.getToolSchemas().stream()
                        .filter(tool -> tool.getName().equals("task_requirement_propose"))
                        .findFirst()
                        .orElseThrow();
        var properties = (Map<?, ?>) schema.getParameters().get("properties");
        assertEquals(3, properties.size());
        assertTrue(properties.containsKey("kind"));
        assertTrue(properties.containsKey("text"));
        assertTrue(properties.containsKey("source_ref"));
        assertFalse(
                toolkit.getToolSchemas().stream()
                        .anyMatch(tool -> tool.getName().contains("confirm")));
    }

    @Test
    void invalidProposalAndInvalidTodoDoNotMutateState() {
        var state = AgentState.builder().build();
        assertEquals(
                ToolResultState.ERROR,
                new RequirementTools()
                        .proposeRequirement(TaskRequirement.Kind.CONSTRAINT, "", "message:1", state)
                        .getState());
        assertEquals(
                ToolResultState.ERROR,
                new TodoTools()
                        .write(List.of(new TodoItem("task", "invalid", null)), state)
                        .getState());
        assertEquals(0, state.getTasksContext().getRevision());
    }

    private final TodoTools tool = new TodoTools();

    @Test
    void successfulWritePreservesContextReceiptAndLegacyTextApi() {
        AgentState state = AgentState.builder().build();
        ToolResultBlock result = tool.write(List.of(new TodoItem("Task", "pending", null)), state);
        String text = assertText(result, ToolResultState.SUCCESS);
        assertEquals("Todo list updated (revision 1; 1 open).", text);
        assertEquals("tasksContext", result.getMetadata().get("context.state_key"));
        assertEquals(
                state.getTasksContext().getRevision(),
                result.getMetadata().get("context.state_revision"));
        assertEquals("receipt", result.getMetadata().get("context.representation"));
        String legacy = tool.todoWrite(List.of(new TodoItem("Task", "pending", null)), state);
        assertEquals(TodoTools.render(state.getTasksContext().getTasks()), legacy);
        assertTrue(legacy.contains("- [ ] Task"));
    }

    @Test
    void receiptKeepsItsCommittedRevisionWhenStateAdvances() {
        var state = stateWithInterleavedTaskReplacement();
        var result = tool.write(List.of(new TodoItem("Original task", "pending", null)), state);

        assertEquals(2, state.getTasksContext().getRevision());
        assertEquals(1L, result.getMetadata().get("context.state_revision"));
        assertEquals(
                "Todo list updated (revision 1; 1 open).",
                assertText(result, ToolResultState.SUCCESS));
    }

    @Test
    void legacyChecklistRendersItsOwnUpdateWhenStateAdvances() {
        var state = stateWithInterleavedTaskReplacement();
        var checklist =
                tool.todoWrite(List.of(new TodoItem("Original task", "pending", null)), state);

        assertEquals("External task", state.getTasksContext().getTasks().get(0).getSubject());
        assertEquals("1 open todo(s):\n- [ ] Original task", checklist);
    }

    private static AgentState stateWithInterleavedTaskReplacement() {
        var context = spy(new TaskContextState());
        var replacement =
                Task.builder().subject("External task").description("External task").build();
        doAnswer(
                        invocation -> {
                            invocation.callRealMethod();
                            context.replaceTasks(List.of(replacement), 1);
                            return null;
                        })
                .when(context)
                .replaceTasks(anyList(), eq(0L));
        return AgentState.builder().tasksContext(context).build();
    }

    @Test
    void nullTodoDoesNotReplaceExistingTasks() {
        AgentState state = AgentState.builder().build();
        tool.write(List.of(new TodoItem("Keep me", "pending", null)), state);
        assertText(
                tool.write(java.util.Arrays.asList((TodoItem) null), state), ToolResultState.ERROR);
        assertEquals("Keep me", state.getTasksContext().getTasks().get(0).getSubject());
    }

    @Test
    void rejectsBlankContentWithoutReplacingExistingTasks() {
        AgentState state = AgentState.builder().build();
        tool.write(List.of(new TodoItem("Keep me", "pending", null)), state);
        assertText(
                tool.write(List.of(new TodoItem(" ", "pending", null)), state),
                ToolResultState.ERROR);
        assertEquals("Keep me", state.getTasksContext().getTasks().get(0).getSubject());
    }

    @Test
    void errorLookingTodoContentIsSuccessfulData() {
        AgentState state = AgentState.builder().build();
        String text =
                assertText(
                        tool.write(
                                List.of(
                                        new TodoItem(
                                                "[ERROR] investigate log entry", "pending", null)),
                                state),
                        ToolResultState.SUCCESS);
        assertEquals("Todo list updated (revision 1; 1 open).", text);
        assertTrue(
                TodoTools.render(state.getTasksContext().getTasks())
                        .contains("[ERROR] investigate log entry"));
    }

    @Test
    void writesFullListIntoTasksContext() {
        AgentState state = AgentState.builder().build();
        String out =
                assertText(
                        tool.write(
                                List.of(
                                        new TodoItem("Investigate bug", "in_progress", "high"),
                                        new TodoItem("Write fix", "pending", null),
                                        new TodoItem("Add test", "pending", "low")),
                                state),
                        ToolResultState.SUCCESS);

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(3, tasks.size());
        assertEquals(Task.State.IN_PROGRESS, tasks.get(0).getState());
        assertEquals("Investigate bug", tasks.get(0).getSubject());
        assertEquals("high", tasks.get(0).getMetadata().get("priority"));
        assertEquals("Todo list updated (revision 1; 3 open).", out);
        assertTrue(TodoTools.render(tasks).contains("Investigate bug"));
    }

    @Test
    void fullReplaceRemovesDroppedItems() {
        AgentState state = AgentState.builder().build();
        tool.write(
                List.of(
                        new TodoItem("A", "completed", null),
                        new TodoItem("B", "in_progress", null)),
                state);
        tool.write(List.of(new TodoItem("B", "completed", null)), state);

        List<Task> tasks = state.getTasksContext().getTasks();
        assertEquals(1, tasks.size());
        assertEquals("B", tasks.get(0).getSubject());
        assertEquals(Task.State.COMPLETED, tasks.get(0).getState());
    }

    @Test
    void preservesIdAcrossRewritesWhenContentMatches() {
        AgentState state = AgentState.builder().build();
        tool.write(List.of(new TodoItem("Stable", "pending", null)), state);
        String firstId = state.getTasksContext().getTasks().get(0).getId();

        tool.write(List.of(new TodoItem("Stable", "in_progress", null)), state);
        String secondId = state.getTasksContext().getTasks().get(0).getId();

        assertEquals(firstId, secondId);
    }

    @Test
    void rejectsMultipleInProgress() {
        AgentState state = AgentState.builder().build();
        String out =
                assertText(
                        tool.write(
                                List.of(
                                        new TodoItem("A", "in_progress", null),
                                        new TodoItem("B", "in_progress", null)),
                                state),
                        ToolResultState.ERROR);
        assertTrue(out.toLowerCase().contains("at most one"));
        // State must be left untouched on rejection.
        assertTrue(state.getTasksContext().getTasks().isEmpty());
    }

    @Test
    void rejectsInvalidStatus() {
        AgentState state = AgentState.builder().build();
        String out =
                assertText(
                        tool.write(List.of(new TodoItem("A", "doing", null)), state),
                        ToolResultState.ERROR);
        assertTrue(out.toLowerCase().contains("invalid status"));
        assertTrue(state.getTasksContext().getTasks().isEmpty());
    }

    @Test
    void clearingListWithEmptyInput() {
        AgentState state = AgentState.builder().build();
        tool.write(List.of(new TodoItem("A", "pending", null)), state);
        String out = assertText(tool.write(List.of(), state), ToolResultState.SUCCESS);
        assertTrue(state.getTasksContext().getTasks().isEmpty());
        assertEquals("Todo list cleared (revision 2).", out);
    }

    @Test
    void missingTaskListDoesNotMatchTodoArguments() {
        assertFalse(TodoTools.matchesTasks(List.of(), null));
    }

    @Test
    void receiptCountsOnlyNonCompletedTasks() {
        AgentState state = AgentState.builder().build();
        tool.write(
                List.of(
                        new TodoItem("Done", "completed", null),
                        new TodoItem("Active", "in_progress", null),
                        new TodoItem("Next", "pending", null)),
                state);
        assertEquals(
                "Todo list updated (revision 1; 2 open).",
                TodoTools.receipt(
                        state.getTasksContext().getRevision(), state.getTasksContext().getTasks()));
        assertEquals("Todo list cleared (revision 4).", TodoTools.receipt(4, List.of()));
    }

    @Test
    void missingStateReturnsError() {
        String out =
                assertText(
                        tool.write(List.of(new TodoItem("A", "pending", null)), null),
                        ToolResultState.ERROR);
        assertFalse(out.isBlank());
        assertTrue(out.toLowerCase().contains("error"));
    }

    private static String assertText(ToolResultBlock result, ToolResultState expected) {
        assertEquals(expected, result.getState());
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
