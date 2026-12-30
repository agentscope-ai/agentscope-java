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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated
class TaskToolTest {
    private final RuntimeContext context = RuntimeContext.empty();
    private final TaskRepository repository = mock(TaskRepository.class);
    private final TaskTool tool = new TaskTool(repository);

    @Test
    void invalidTaskStatusIsAnErrorBeforeRepositoryAccess() {
        TaskRepository repository = mock(TaskRepository.class);
        TaskTool tool = new TaskTool(repository);
        assertTrue(
                assertText(tool.taskList(RuntimeContext.empty(), "runnning"), ToolResultState.ERROR)
                        .contains("status: invalid_request"));
        verifyNoInteractions(repository);
    }

    @Test
    void runningFilterAndStatusTextAreStableUnderTurkishLocale() {
        String session = context.getSessionId();
        var running = new BackgroundTask("running-task", "agent", new CompletableFuture<>());
        var completed =
                new BackgroundTask(
                        "completed-task", "agent", CompletableFuture.completedFuture("done"));
        var failed =
                new BackgroundTask(
                        "failed-task",
                        "agent",
                        CompletableFuture.failedFuture(new IllegalStateException()));
        when(repository.listTasks(context, session, TaskStatus.RUNNING))
                .thenReturn(List.of(running));
        when(repository.listTasks(context, session, null)).thenReturn(List.of(running, completed));
        when(repository.getTask(context, session, "running-task")).thenReturn(running);
        when(repository.getTask(context, session, "failed-task")).thenReturn(failed);

        Locale original = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            String filtered =
                    assertText(tool.taskList(context, " running "), ToolResultState.SUCCESS);
            assertTrue(filtered.contains("task_id: running-task"), filtered);
            assertFalse(filtered.contains("task_id: completed-task"), filtered);
            assertTrue(filtered.contains("status: running"), filtered);

            for (String unfiltered : new String[] {null, " ", "all"}) {
                String output =
                        assertText(tool.taskList(context, unfiltered), ToolResultState.SUCCESS);
                assertTrue(output.contains("task_id: completed-task"), output);
            }
            String details =
                    assertText(
                            tool.taskOutput(context, "running-task", false, null),
                            ToolResultState.SUCCESS);
            assertTrue(details.contains("\nstatus: Running\n"), details);
            String cancel =
                    assertText(tool.taskCancel(context, "failed-task"), ToolResultState.SUCCESS);
            assertTrue(cancel.contains("\nstatus: failed\n"), cancel);

            when(repository.listTasks(context, session, TaskStatus.RUNNING)).thenReturn(List.of());
            assertEquals(
                    "No background tasks tracked with status 'running'.",
                    assertText(tool.taskList(context, "RUNNING"), ToolResultState.SUCCESS));
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }

    @Test
    void readsFullPartialResultAndMarksDelivered() {
        String source =
                "status: max_iterations\ngenerate_reason: MAX_ITERATIONS\nnote: partial\nreply:\n"
                        + "测😀试".repeat(6000);
        var task = new BackgroundTask("large", "agent", CompletableFuture.completedFuture(source));
        when(repository.getTask(context, null, "large")).thenReturn(task);

        String output =
                assertText(tool.taskOutput(context, "large", false, null), ToolResultState.SUCCESS);

        assertTrue(output.endsWith("\nResult:\n" + source));
        verify(repository).markDelivered(context, null, "large");
    }

    @Test
    void invalidTaskIdsAreErrorsBeforeRepositoryAccess() {
        assertTrue(
                assertText(tool.taskOutput(context, " ", false, null), ToolResultState.ERROR)
                        .contains("status: invalid_request"));
        assertTrue(
                assertText(tool.taskCancel(context, null), ToolResultState.ERROR)
                        .contains("status: invalid_request"));
        verifyNoInteractions(repository);
    }

    @Test
    void unknownTaskIdsRetainNotFoundStatus() {
        String output =
                assertText(tool.taskOutput(context, "missing", false, null), ToolResultState.ERROR);
        assertTrue(output.contains("status: not_found\ntask_id: missing"));
        assertTrue(output.contains("This is not running"));
        assertTrue(
                assertText(tool.taskCancel(context, "missing"), ToolResultState.ERROR)
                        .contains("status: not_found\ntask_id: missing"));
    }

    @Test
    void completedErrorLookingContentIsRetrievedSuccessfullyAndMarkedDelivered() {
        BackgroundTask task =
                new BackgroundTask(
                        "done", "agent", CompletableFuture.completedFuture("Error: log content"));
        when(repository.getTask(context, context.getSessionId(), "done")).thenReturn(task);

        String output =
                assertText(tool.taskOutput(context, "done", false, null), ToolResultState.SUCCESS);

        assertTrue(output.contains("Error: log content"));
        verify(repository).markDelivered(context, context.getSessionId(), "done");
    }

    @Test
    void failedTaskIsReportedAsError() {
        CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(
                new IllegalStateException(
                        "child failed", new IllegalArgumentException("invalid field")));
        BackgroundTask task = new BackgroundTask("failed", "agent", failed);
        when(repository.getTask(context, context.getSessionId(), "failed")).thenReturn(task);

        String output =
                assertText(tool.taskOutput(context, "failed", false, null), ToolResultState.ERROR);

        assertTrue(output.contains("Failed: child failed"));
        assertTrue(output.endsWith("\nError:\nchild failed\nCause: invalid field"));
    }

    @Test
    void cancelledTaskIsReportedAsInterrupted() {
        CompletableFuture<String> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);
        BackgroundTask task = new BackgroundTask("cancelled", "agent", cancelled);
        when(repository.getTask(context, context.getSessionId(), "cancelled")).thenReturn(task);

        assertText(tool.taskOutput(context, "cancelled", false, null), ToolResultState.INTERRUPTED);
    }

    @Test
    void interruptedWaitPreservesThreadFlagAndReportsInterruptedState() {
        BackgroundTask task = new BackgroundTask("pending", "agent", new CompletableFuture<>());
        when(repository.getTask(context, context.getSessionId(), "pending")).thenReturn(task);
        Thread.currentThread().interrupt();
        try {
            String output =
                    assertText(
                            tool.taskOutput(context, "pending", true, 100L),
                            ToolResultState.INTERRUPTED);
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(output.contains("status: interrupted\ntask_id: pending"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @Timeout(5)
    void taskOutputManagesItsOwnWaitBeyondOrdinaryToolTimeout() {
        BackgroundTask task =
                new BackgroundTask(
                        "late",
                        "agent",
                        CompletableFuture.supplyAsync(
                                () -> "late result",
                                CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)));
        when(repository.getTask(context, context.getSessionId(), "late")).thenReturn(task);
        Toolkit toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .executionConfig(
                                        ExecutionConfig.builder()
                                                .timeout(Duration.ofMillis(50))
                                                .build())
                                .build());
        toolkit.registerTool(tool);
        Map<String, Object> input = Map.of("task_id", "late", "block", true, "timeout", 1000);
        ToolUseBlock toolCall =
                ToolUseBlock.builder().id("task-output").name("task_output").input(input).build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .input(input)
                                        .runtimeContext(context)
                                        .build())
                        .block(Duration.ofSeconds(4));

        String output = assertText(result, ToolResultState.SUCCESS);
        assertTrue(output.contains("late result"));
    }
}
