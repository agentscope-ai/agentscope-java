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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.state.TaskRequirement;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.TodoTools.TodoItem;
import io.agentscope.core.util.JsonSchemaUtils;
import java.util.Collections;
import java.util.LinkedHashMap;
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
        assertEquals(
                TodoTools.argsDigest(List.of(new TodoItem("Task", "pending", null))),
                result.getMetadata().get("context.args_digest"));
        String legacy = tool.todoWrite(List.of(new TodoItem("Task", "pending", null)), state);
        assertEquals(TodoTools.render(state.getTasksContext().getTasks()), legacy);
        assertTrue(legacy.contains("- [ ] Task"));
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
    void argsDigestCoversOnlyTheSuppliedArguments() {
        var items = List.of(new TodoItem("Task", "pending", "high"));
        String digest = TodoTools.argsDigest(items);

        // The same arguments replayed as JSON hash identically.
        assertEquals(
                digest,
                TodoTools.argsDigest(
                        List.of(
                                Map.of(
                                        "content",
                                        "Task",
                                        "status",
                                        "pending",
                                        "priority",
                                        "high"))));
        assertNotEquals(
                digest, TodoTools.argsDigest(List.of(new TodoItem("Task", "pending", null))));
        assertNull(TodoTools.argsDigest("not a list"));
    }

    @Test
    void argsDigestEncodesFieldsUnambiguously() {
        String twoItems =
                TodoTools.argsDigest(
                        List.of(
                                new TodoItem("x", "pending", null),
                                new TodoItem("y", "pending", "high")));

        // Length prefixes keep a crafted value from standing in for two items, whatever
        // separators the content contains.
        assertNotEquals(
                twoItems,
                TodoTools.argsDigest(List.of(new TodoItem("x-7:PENDING1:y", "pending", "high"))));
        assertNotEquals(
                twoItems,
                TodoTools.argsDigest(
                        List.of(new TodoItem("x\0null\1PENDING\0y", "pending", "high"))));
    }

    @Test
    void argsDigestRejectsShapesWriteWouldNotAccept() {
        // Blank content, an invalid status, and multiple in_progress items are rejected by
        // write(); so are values that are not strings and items that are neither maps nor
        // TodoItems.
        assertNull(TodoTools.argsDigest(List.of(new TodoItem(null, "pending", null))));
        assertNull(TodoTools.argsDigest(List.of(new TodoItem(" ", "pending", null))));
        assertNull(TodoTools.argsDigest(List.of(new TodoItem("Task", "doing", null))));
        assertNull(
                TodoTools.argsDigest(
                        List.of(
                                new TodoItem("A", "in_progress", null),
                                new TodoItem("B", "in_progress", null))));
        assertNull(
                TodoTools.argsDigest(
                        List.of(Map.of("content", 123, "status", "pending", "priority", "high"))));
        assertNull(
                TodoTools.argsDigest(
                        List.of(Map.of("content", "Task", "status", 123, "priority", "high"))));
        assertNull(
                TodoTools.argsDigest(
                        List.of(Map.of("content", "Task", "status", "pending", "priority", 1))));
        assertNull(TodoTools.argsDigest(List.of("verify")));
        assertNull(TodoTools.argsDigest(Collections.singletonList(null)));
        // No list at all is not the same as an empty one, which clears the todo list.
        assertNull(TodoTools.argsDigest(null));
        assertNotNull(TodoTools.argsDigest(List.of()));
    }

    @Test
    void argsDigestNormalizesLikeWrite() {
        // Whitespace, case, an omitted status and an unusable priority mean the same to write().
        assertEquals(
                TodoTools.argsDigest(List.of(new TodoItem("Task", " IN_PROGRESS ", " HIGH "))),
                TodoTools.argsDigest(
                        List.of(
                                Map.of(
                                        "content", "Task",
                                        "status", "in_progress",
                                        "priority", "high"))));
        assertEquals(
                TodoTools.argsDigest(List.of(new TodoItem("Task", null, null))),
                TodoTools.argsDigest(List.of(Map.of("content", "Task", "priority", "urgent"))));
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

    @Test
    void displayFieldsSurviveToolInputAndStateSerialization() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TodoItem item =
                mapper.readValue(
                        """
                        {"content":"Compare notices","status":"completed","priority":"high",
                         "description":"Compare Anhui and Nanjing notices",
                         "expectedOutcome":"A concise comparison","outcome":"Found two differences",
                         "metadata":{"region":"east","display":{"expanded":true}}}
                        """,
                        TodoItem.class);
        AgentState state = AgentState.builder().build();
        String result = assertText(tool.write(List.of(item), state), ToolResultState.SUCCESS);
        AgentState restored = mapper.readValue(mapper.writeValueAsString(state), AgentState.class);
        Task task = restored.getTasksContext().getTasks().get(0);
        assertEquals("Compare Anhui and Nanjing notices", task.getDescription());
        assertEquals("A concise comparison", task.getMetadata().get("expectedOutcome"));
        assertEquals("Found two differences", task.getMetadata().get("outcome"));
        assertEquals("east", task.getMetadata().get("region"));
        assertEquals(Map.of("expanded", true), task.getMetadata().get("display"));
        assertEquals("high", task.getMetadata().get("priority"));
        assertEquals("Todo list updated (revision 1; 0 open).", result);
        String checklist = TodoTools.render(restored.getTasksContext().getTasks());
        assertTrue(checklist.contains("Compare Anhui and Nanjing notices"));
        assertTrue(checklist.contains("Expected outcome: A concise comparison"));
        assertTrue(checklist.contains("Outcome: Found two differences"));
        assertFalse(checklist.contains("east"));
    }

    @Test
    void optionalDisplayFieldsDoNotBecomeRequired() {
        Map<String, Object> schema = JsonSchemaUtils.generateSchemaFromClass(TodoItem.class);
        Map<?, ?> properties = (Map<?, ?>) schema.get("properties");
        for (String name : List.of("description", "expectedOutcome", "outcome", "metadata")) {
            assertTrue(properties.containsKey(name), name);
            assertFalse(((List<?>) schema.getOrDefault("required", List.of())).contains(name));
        }
    }

    @Test
    void statusOnlyRewritePreservesDisplayFieldsAndAllowsExplicitUpdates() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AgentState state = AgentState.builder().build();
        TodoItem item =
                mapper.readValue(
                        """
                        {"content":"Task","description":"Details","expectedOutcome":"Expected",
                         "outcome":"Working","metadata":{"region":"east","priority":"invalid"}}
                        """,
                        TodoItem.class);
        tool.write(List.of(item), state);
        Task first = state.getTasksContext().getTasks().get(0);
        assertFalse(first.getMetadata().containsKey("priority"));
        tool.write(List.of(new TodoItem("Task", "completed", "low")), state);
        Task updated = state.getTasksContext().getTasks().get(0);
        assertEquals(first.getId(), updated.getId());
        assertEquals(first.getCreatedAt(), updated.getCreatedAt());
        assertEquals("Details", updated.getDescription());
        assertEquals("Expected", updated.getMetadata().get("expectedOutcome"));
        assertEquals("Working", updated.getMetadata().get("outcome"));
        assertEquals("east", updated.getMetadata().get("region"));
        assertEquals(Task.State.COMPLETED, updated.getState());
        TodoItem cleared =
                mapper.readValue(
                        """
                        {"content":"Task","status":"completed","description":"","outcome":"Done",
                         "metadata":{"region":null,"expectedOutcome":null,"outcome":"ignored","priority":"invalid"}}
                        """,
                        TodoItem.class);
        tool.write(List.of(cleared), state);
        Task last = state.getTasksContext().getTasks().get(0);
        assertEquals("", last.getDescription());
        assertEquals(Map.of("priority", "low", "outcome", "Done"), last.getMetadata());
    }

    @Test
    void legacyJsonRetainsExistingTextAndDescription() throws Exception {
        TodoItem item =
                new ObjectMapper()
                        .readValue(
                                "{\"content\":\"Task\",\"status\":\"pending\",\"priority\":\"high\"}",
                                TodoItem.class);
        AgentState state = AgentState.builder().build();
        assertEquals(
                "1 open todo(s):\n- [ ] Task (priority: high)",
                tool.todoWrite(List.of(item), state));
        assertEquals("Task", state.getTasksContext().getTasks().get(0).getDescription());
    }

    @Test
    void toolkitAcceptsDisplayMetadataThroughModelFacingSchema() {
        AgentState state = AgentState.builder().build();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);
        Map<String, Object> input =
                Map.of(
                        "todos",
                        List.of(
                                Map.of(
                                        "content",
                                        "Task",
                                        "status",
                                        "pending",
                                        "description",
                                        "Details",
                                        "expectedOutcome",
                                        "Expected",
                                        "outcome",
                                        "Working",
                                        "metadata",
                                        Map.of("display", Map.of("expanded", true)))));
        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(
                                                ToolUseBlock.builder()
                                                        .id("todo-call")
                                                        .name("todo_write")
                                                        .input(input)
                                                        .build())
                                        .runtimeContext(
                                                RuntimeContext.builder().agentState(state).build())
                                        .build())
                        .block();
        assertText(result, ToolResultState.SUCCESS);
        assertEquals(
                TodoTools.argsDigest(input.get("todos")),
                result.getMetadata().get("context.args_digest"));
        Task task = state.getTasksContext().getTasks().get(0);
        assertEquals("Details", task.getDescription());
        assertEquals(Map.of("expanded", true), task.getMetadata().get("display"));
    }

    @Test
    void receiptTracksSuppliedDisplayFieldsAndIgnoresMetadataKeyOrder() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TodoItem item =
                mapper.readValue(
                        """
                        {"content":"Task","description":"Details","expectedOutcome":"Expected",
                         "outcome":"Done","metadata":{"display":{"color":"blue","expanded":true},"old":null}}
                        """,
                        TodoItem.class);
        var state = AgentState.builder().build();
        var result = tool.write(List.of(item), state);
        var digest = result.getMetadata().get("context.args_digest");
        Map<?, ?> replay =
                mapper.readValue(
                        """
                        {"content":"Task","description":"Details","expectedOutcome":"Expected",
                         "outcome":"Done","metadata":{"old":null,"display":{"expanded":true,"color":"blue"}}}
                        """,
                        Map.class);
        assertEquals(digest, TodoTools.argsDigest(List.of(replay)));
        for (String field : List.of("description", "expectedOutcome", "outcome", "metadata")) {
            var changed = new LinkedHashMap<>(replay);
            changed.remove(field);
            assertNotEquals(digest, TodoTools.argsDigest(List.of(changed)), field);
        }
        var rewrite = tool.write(List.of(new TodoItem("Task", "completed", null)), state);
        assertEquals(
                TodoTools.argsDigest(List.of(Map.of("content", "Task", "status", "completed"))),
                rewrite.getMetadata().get("context.args_digest"));
        assertNull(TodoTools.argsDigest(List.of(Map.of("content", "Task", "metadata", "bad"))));
        assertNull(TodoTools.argsDigest(List.of(Map.of("content", "Task", "description", 42))));
    }

    @Test
    void unserializableDisplayMetadataDoesNotReplaceTasks() {
        var state = AgentState.builder().build();
        tool.write(List.of(new TodoItem("Original", "pending", null)), state);
        var snapshot = state.getTasksContext().snapshot();
        var invalid =
                new TodoItem(
                        "Replacement",
                        "pending",
                        null,
                        null,
                        null,
                        null,
                        Map.of("bad", new Object()));

        assertNull(TodoTools.argsDigest(List.of(invalid)));
        assertText(tool.write(List.of(invalid), state), ToolResultState.ERROR);
        assertEquals(snapshot.getRevision(), state.getTasksContext().getRevision());
        assertEquals(snapshot.getTasks(), state.getTasksContext().getTasks());
    }

    private static String assertText(ToolResultBlock result, ToolResultState expected) {
        assertEquals(expected, result.getState());
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
