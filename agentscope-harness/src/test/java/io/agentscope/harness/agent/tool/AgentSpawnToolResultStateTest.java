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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertNoErrorMetadata;
import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.DelegatedPermission;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.RemoteSubagentTransport;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskRunSpec;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

class AgentSpawnToolResultStateTest {
    private final Agent agent = mock(Agent.class);
    private final TaskRepository repository = mock(TaskRepository.class);
    private final RuntimeContext context =
            RuntimeContext.builder()
                    .sessionId("parent")
                    .agentState(AgentState.builder().sessionId("parent").build())
                    .build();

    private AgentSpawnTool tool(SubagentDeclaration declaration) {
        return new AgentSpawnTool(
                new DefaultAgentManager(
                        List.of(new SubagentEntry("worker", "worker", rc -> agent, declaration)),
                        null),
                repository,
                0);
    }

    private AgentSpawnTool localTool(boolean persist) {
        return tool(
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("worker")
                        .inlineAgentsBody("worker")
                        .persistSession(persist)
                        .build());
    }

    private static String key(ToolResultBlock result) {
        return assertText(result, ToolResultState.SUCCESS)
                .lines()
                .filter(line -> line.startsWith("agent_key: "))
                .findFirst()
                .orElseThrow()
                .substring("agent_key: ".length());
    }

    @Test
    void spawnAndSendFailuresCarryErrorState() {
        AgentSpawnTool tool = localTool(false);
        assertText(
                tool.agentSpawn(context, null, "missing", null, true, null, 1, null).block(),
                ToolResultState.ERROR);
        assertText(
                tool.agentSend(context, null, null, null, "hello", 1).block(),
                ToolResultState.ERROR);
        assertText(
                tool.agentSend(context, null, "key", "label", "hello", 1).block(),
                ToolResultState.ERROR);
        assertText(
                tool.agentSend(context, null, "missing", null, "hello", 1).block(),
                ToolResultState.ERROR);
        assertText(
                tool.agentSend(context, null, null, "missing", "hello", 1).block(),
                ToolResultState.ERROR);
        assertText(
                tool.agentSend(context, null, "key", null, " ", 1).block(), ToolResultState.ERROR);
        assertText(
                tool.agentSpawn(context, null, "worker", null, true, "label", 1, null).block(),
                ToolResultState.SUCCESS);
        assertText(
                tool.agentSpawn(context, null, "worker", null, true, "label", 1, null).block(),
                ToolResultState.ERROR);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Error: connection refused", "[ERROR] log content"})
    void syncReplyIsSuccessfulRegardlessOfText(String reply) {
        when(agent.call(anyList()))
                .thenReturn(
                        Mono.just(
                                Msg.builder().role(MsgRole.ASSISTANT).textContent(reply).build()));
        AgentSpawnTool tool = localTool(true);
        ToolResultBlock spawned =
                tool.agentSpawn(context, null, "worker", "go", true, "worker", 1, null).block();
        String agentKey = key(spawned);
        assertTrue(assertText(spawned, ToolResultState.SUCCESS).endsWith(reply));
        assertTrue(
                assertText(
                                tool.agentSend(context, null, agentKey, null, "next", 1).block(),
                                ToolResultState.SUCCESS)
                        .endsWith(reply));
        assertTrue(
                assertText(
                                tool.agentSpawn(
                                                context, null, "worker", "again", true, "worker", 1,
                                                null)
                                        .block(),
                                ToolResultState.SUCCESS)
                        .endsWith(reply));
        assertText(tool.agentList(), ToolResultState.SUCCESS);
    }

    @ParameterizedTest
    @EnumSource(GenerateReason.class)
    void syncSpawnSendReuseAndRestorePreserveCompletionReasonAndDocuments(GenerateReason reason) {
        boolean asking = reason == GenerateReason.PERMISSION_ASKING;
        ToolUseBlock pending =
                new ToolUseBlock("pending", "write", Map.of()).withState(ToolCallState.ASKING);
        Msg reply =
                asking
                        ? Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .content(List.of(pending))
                                .generateReason(reason)
                                .build()
                        : replyWithDocument(reason);
        when(agent.call(anyList())).thenReturn(Mono.just(reply));
        AgentSpawnTool tool = localTool(true);
        ToolResultBlock spawned =
                tool.agentSpawn(context, null, "worker", "go", "worker", 1, null).block();
        String agentKey = asking ? delegatedPermission(spawned).key() : key(spawned);
        ToolResultBlock sent = tool.agentSend(context, null, agentKey, null, "next", 1).block();
        ToolResultBlock reused =
                tool.agentSpawn(context, null, "worker", "again", "worker", 1, null).block();
        ToolResultBlock restored =
                localTool(true).agentSend(context, null, agentKey, null, "restore", 1).block();

        for (ToolResultBlock result : List.of(spawned, sent, reused, restored)) {
            assertNoErrorMetadata(result);
            if (asking) {
                assertEquals(
                        new DelegatedPermission(agentKey, List.of(pending)),
                        delegatedPermission(result));
            } else {
                assertLocalReply(assertText(result, ToolResultState.SUCCESS), reply, true);
            }
        }
    }

    private static DelegatedPermission delegatedPermission(ToolResultBlock result) {
        assertEquals(ToolResultState.SUSPENDED, result.getState());
        assertTrue(result.getOutput().isEmpty());
        return assertInstanceOf(
                DelegatedPermission.class,
                result.getMetadata().get(DelegatedPermission.METADATA_KEY));
    }

    @ParameterizedTest
    @EnumSource(GenerateReason.class)
    void asyncSpawnSendAndReusePreserveCompletionReasonAndDocuments(GenerateReason reason) {
        Msg reply = replyWithDocument(reason);
        when(agent.call(anyList())).thenReturn(Mono.just(reply));
        AgentSpawnTool tool = localTool(true);
        ToolResultBlock spawned =
                tool.agentSpawn(context, null, "worker", "go", "worker", 0, null).block();
        String agentKey = key(spawned);
        assertText(
                tool.agentSend(context, null, agentKey, null, "next", 0).block(),
                ToolResultState.SUCCESS);
        assertText(
                tool.agentSpawn(context, null, "worker", "again", "worker", 0, null).block(),
                ToolResultState.SUCCESS);

        ArgumentCaptor<TaskRunSpec> specs = ArgumentCaptor.forClass(TaskRunSpec.class);
        verify(repository, times(3))
                .putTask(eq(context), anyString(), eq("worker"), eq("parent"), specs.capture());
        for (TaskRunSpec spec : specs.getAllValues()) {
            TaskRunSpec.LocalTaskRunSpec local =
                    assertInstanceOf(TaskRunSpec.LocalTaskRunSpec.class, spec);
            String result = local.execution().get();
            assertLocalReply(result, reply, false);
            BackgroundTask task =
                    new BackgroundTask("task", "worker", CompletableFuture.completedFuture(result));
            assertEquals(TaskStatus.COMPLETED, task.getTaskStatus());
            assertNull(task.getError());
            when(repository.getTask(context, "parent", "task")).thenReturn(task);
            ToolResultBlock output =
                    new TaskTool(repository).taskOutput(context, "task", false, 0L);
            assertNoErrorMetadata(output);
            assertTrue(
                    assertText(output, ToolResultState.SUCCESS).endsWith("\nResult:\n" + result));
        }
    }

    private static Msg replyWithDocument(GenerateReason reason) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(
                        List.of(
                                TextBlock.builder()
                                        .text("[ERROR] log content\nFindings so far.")
                                        .build(),
                                DocumentBlock.builder()
                                        .name("report.pdf")
                                        .mimeType("application/pdf")
                                        .source(
                                                URLSource.builder()
                                                        .url("https://example.com/report.pdf")
                                                        .build())
                                        .build()))
                .generateReason(reason)
                .build();
    }

    private static void assertLocalReply(String result, Msg reply, boolean sync) {
        String rendered = DocumentReferenceRenderer.renderMessageText(reply);
        if (reply.getGenerateReason() == GenerateReason.MAX_ITERATIONS) {
            assertTrue(
                    result.contains("status: max_iterations\ngenerate_reason: MAX_ITERATIONS\n"));
            assertEquals(
                    1L,
                    result.lines().filter(line -> line.equals("status: max_iterations")).count());
            assertTrue(result.contains("partial result"));
            assertFalse(result.contains("status: ok"));
            assertTrue(result.endsWith("\nreply:\n" + rendered));
        } else if (sync) {
            assertTrue(result.endsWith("\nstatus: ok\nreply:\n" + rendered));
            assertFalse(result.contains("generate_reason:"));
        } else {
            assertEquals(rendered, result);
        }
    }

    @Test
    void executionExceptionIsNotASuccessfulReply() {
        when(agent.call(anyList()))
                .thenReturn(Mono.error(new IllegalStateException("child failed")));
        AgentSpawnTool tool = localTool(true);
        String agentKey =
                key(
                        tool.agentSpawn(context, null, "worker", null, true, "worker", 1, null)
                                .block());
        assertTrue(
                assertText(
                                tool.agentSend(context, null, agentKey, null, "go", 1).block(),
                                ToolResultState.ERROR)
                        .contains("child failed"));
        assertText(
                tool.agentSpawn(context, null, "worker", "go", true, "worker", 1, null).block(),
                ToolResultState.ERROR);
    }

    @Test
    void asyncExecutionExceptionMarksTaskFailedAndTaskOutputError() throws Exception {
        when(agent.call(anyList()))
                .thenReturn(Mono.error(new IllegalStateException("child failed")));
        AgentSpawnTool tool = localTool(true);
        AtomicReference<BackgroundTask> taskRef = new AtomicReference<>();

        when(repository.putTask(
                        eq(context),
                        anyString(),
                        eq("worker"),
                        eq("parent"),
                        any(TaskRunSpec.class)))
                .thenAnswer(
                        invocation -> {
                            CompletableFuture<String> future = new CompletableFuture<>();
                            TaskRunSpec.LocalTaskRunSpec local = invocation.getArgument(4);
                            CompletableFuture.runAsync(
                                    () -> {
                                        try {
                                            future.complete(local.execution().get());
                                        } catch (Throwable error) {
                                            future.completeExceptionally(error);
                                        }
                                    });
                            BackgroundTask task = new BackgroundTask("task", "worker", future);
                            taskRef.set(task);
                            return task;
                        });
        when(repository.getTask(eq(context), eq("parent"), anyString()))
                .thenAnswer(invocation -> taskRef.get());

        ToolResultBlock spawned =
                tool.agentSpawn(context, null, "worker", "go", true, "worker", 0, null).block();
        assertText(spawned, ToolResultState.SUCCESS);

        BackgroundTask task = taskRef.get();
        assertTrue(task.waitForCompletion(5000));
        assertEquals(TaskStatus.FAILED, task.getTaskStatus());
        assertText(
                new TaskTool(repository).taskOutput(context, task.getTaskId(), false, 0L),
                ToolResultState.ERROR);
    }

    @Test
    void asyncSubmissionAndReuseAreSuccessful() {
        AgentSpawnTool tool = localTool(true);
        assertText(tool.agentList(), ToolResultState.SUCCESS);
        String agentKey =
                key(
                        tool.agentSpawn(context, null, "worker", "go", true, "worker", 0, null)
                                .block());
        assertText(
                tool.agentSpawn(context, null, "worker", null, true, "worker", 0, null).block(),
                ToolResultState.SUCCESS);
        assertText(
                tool.agentSpawn(context, null, "worker", "again", true, "worker", 0, null).block(),
                ToolResultState.SUCCESS);
        assertText(
                tool.agentSend(context, null, agentKey, null, "again", 0).block(),
                ToolResultState.SUCCESS);
    }

    @Test
    void toolkitPreservesReactiveResultStateAndUnquotedOutput() {
        AgentSpawnTool tool = localTool(false);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);
        ToolUseBlock call =
                ToolUseBlock.builder()
                        .id("call")
                        .name("agent_send")
                        .input(Map.of("agent_key", "missing", "message", "hello"))
                        .content("{\"agent_key\":\"missing\",\"message\":\"hello\"}")
                        .build();
        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(call).build())
                        .block(Duration.ofSeconds(5));
        assertEquals("Error: Unknown agent_key.", assertText(result, ToolResultState.ERROR));
    }

    @Test
    void remoteSuccessFailureAndCancellationUseTaskState() {
        AgentSpawnTool tool =
                tool(
                        SubagentDeclaration.builder()
                                .name("worker")
                                .description("worker")
                                .url("http://unused.invalid")
                                .build());
        tool.setRemoteTransport(mock(RemoteSubagentTransport.class));
        CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("remote failed"));
        CompletableFuture<String> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);
        when(repository.putTask(
                        eq(context),
                        anyString(),
                        eq("worker"),
                        eq("parent"),
                        any(TaskRunSpec.class)))
                .thenReturn(
                        new BackgroundTask(
                                "ok",
                                "worker",
                                CompletableFuture.completedFuture("[ERROR] just data")))
                .thenReturn(new BackgroundTask("failed", "worker", failed))
                .thenReturn(new BackgroundTask("cancelled", "worker", cancelled));
        assertTrue(
                assertText(
                                tool.agentSpawn(context, null, "worker", "go", true, null, 1, null)
                                        .block(),
                                ToolResultState.SUCCESS)
                        .endsWith("[ERROR] just data"));
        assertTrue(
                assertText(
                                tool.agentSpawn(context, null, "worker", "go", true, null, 1, null)
                                        .block(),
                                ToolResultState.ERROR)
                        .contains("remote failed"));
        assertText(
                tool.agentSpawn(context, null, "worker", "go", true, null, 1, null).block(),
                ToolResultState.INTERRUPTED);
    }

    @Test
    void legacyCallbackUsesThePolicyOfTheSubmittedTask(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var callback = ArgumentCaptor.forClass(TaskRepository.TaskCompletionCallback.class);
        var tool = localTool(false);
        try (var bus = new WorkspaceMessageBus(new LocalFilesystem(dir, true, 10), "/bus")) {
            SubagentsMiddleware.wireMessageBus(repository, bus, "parent");
            verify(repository).setCompletionCallback(callback.capture());
            when(repository.putTask(any(), anyString(), eq("worker"), eq("parent"), any()))
                    .thenAnswer(
                            invocation -> {
                                String taskId = invocation.getArgument(1);
                                callback.getValue()
                                        .onCompleted(
                                                invocation.getArgument(0),
                                                taskId,
                                                "worker",
                                                "parent",
                                                "done");
                                return new BackgroundTask(
                                        taskId,
                                        "worker",
                                        CompletableFuture.completedFuture("done"));
                            });
            assertText(
                    tool.agentSpawn(context, null, "worker", "quiet", true, null, 0, null, false)
                            .block(),
                    ToolResultState.SUCCESS);
            assertEquals(
                    1, bus.backgroundCompletions(context.getUserId(), "parent", 10).block().size());
            assertTrue(bus.backgroundWakeups().block().isEmpty());
            assertText(
                    tool.agentSpawn(context, null, "worker", "default", true, null, 0, null)
                            .block(),
                    ToolResultState.SUCCESS);
            assertEquals(1, bus.backgroundWakeups().block().size());
        }
    }

    @Test
    void remoteTaskKeepsCompletionPolicyWhenSyncWaitExpires() {
        AgentSpawnTool tool =
                tool(
                        SubagentDeclaration.builder()
                                .name("worker")
                                .description("worker")
                                .url("http://unused.invalid")
                                .build());
        tool.setRemoteTransport(mock(RemoteSubagentTransport.class));
        var completion = new CompletableFuture<String>();
        var spec = ArgumentCaptor.forClass(TaskRunSpec.RemoteTaskRunSpec.class);
        when(repository.putTask(
                        any(RuntimeContext.class),
                        anyString(),
                        eq("worker"),
                        eq("parent"),
                        spec.capture()))
                .thenReturn(new BackgroundTask("remote", "worker", completion));

        String result =
                assertText(
                        tool.agentSpawn(context, null, "worker", "go", true, null, 1, null, false)
                                .block(Duration.ofSeconds(5)),
                        ToolResultState.SUCCESS);
        assertTrue(result.contains("status: timeout\ntask_id: "));
        assertEquals(Boolean.FALSE, spec.getValue().wakeOnCompletion());
        assertFalse(completion.isDone());
        completion.complete("late result");
    }
}
