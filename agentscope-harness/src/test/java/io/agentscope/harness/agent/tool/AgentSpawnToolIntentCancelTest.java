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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.coordination.CancelIntent;
import io.agentscope.harness.agent.coordination.CancelIntentStore;
import io.agentscope.harness.agent.coordination.InMemoryCancelIntentStore;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.RemoteSubagentTransport;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskRunSpec;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The link between a stop and the remote task it spawned.
 *
 * <p>The pieces are tested separately elsewhere: the store, the boundary host, the gateway entry
 * point, and the repository's own cancel. What was never exercised end to end is the middle: the
 * spawn tool, blocked waiting for a remote child, must notice an intent written by another request
 * and turn it into a cancel for the task it submitted. Without this the earlier defect — the store
 * being read from the wrong context and always coming back null — passed every test.
 */
class AgentSpawnToolIntentCancelTest {

    private final TaskRepository repository = mock(TaskRepository.class);
    private final RuntimeContext context =
            RuntimeContext.builder()
                    .sessionId("parent")
                    .agentState(AgentState.builder().sessionId("parent").build())
                    .build();

    @Test
    @DisplayName("an intent recorded while the tool waits cancels the submitted remote task")
    @Timeout(30)
    void recordedIntentCancelsTheWaitingRemoteCall() throws Exception {
        CancelIntentStore store = new InMemoryCancelIntentStore();
        context.put(CancelIntentStore.class, store);

        CompletableFuture<String> never = new CompletableFuture<>();
        CountDownLatch submitted = new CountDownLatch(1);
        when(repository.putTask(
                        any(), anyString(), eq("worker"), eq("parent"), any(TaskRunSpec.class)))
                .thenAnswer(
                        ignored -> {
                            submitted.countDown();
                            return new BackgroundTask("task_1", "worker", never);
                        });

        AgentSpawnTool tool = remoteTool();
        CompletableFuture<ToolResultBlock> call =
                CompletableFuture.supplyAsync(
                        () ->
                                tool.agentSpawn(context, null, "worker", "go", true, null, 30, null)
                                        .block(Duration.ofSeconds(20)));

        // Wait until this call owns a submitted remote task before simulating a stop from another
        // request.
        assertTrue(submitted.await(5, TimeUnit.SECONDS), "remote task was not submitted");
        store.request("parent", CancelIntent.sessionScoped("user-stop", Duration.ofMinutes(1)))
                .block();

        ToolResultBlock result = call.get(15, TimeUnit.SECONDS);

        String text = ToolResultAssertions.assertText(result, ToolResultState.INTERRUPTED);
        assertTrue(
                text.contains("status: cancelled"),
                "the waiting call must report a cancellation instead of running out its timeout: "
                        + text);
        // cancelTask is the hop that writes the flag and calls the transport; asserting it here is
        // what keeps the intent layer connected to the protocol cancel.
        verify(repository, timeout(2_000)).cancelTask(any(), eq("parent"), anyString());
    }

    @Test
    @DisplayName("an already recorded intent prevents the remote submit")
    @Timeout(30)
    void recordedIntentPreventsSubmission() {
        CancelIntentStore store = new InMemoryCancelIntentStore();
        context.put(CancelIntentStore.class, store);
        store.request("parent", CancelIntent.sessionScoped("user-stop", Duration.ofMinutes(1)))
                .block();

        AgentSpawnTool tool = remoteTool();
        ToolResultBlock result =
                tool.agentSpawn(context, null, "worker", "go", true, null, 30, null)
                        .block(Duration.ofSeconds(10));

        String text = ToolResultAssertions.assertText(result, ToolResultState.INTERRUPTED);
        assertTrue(
                text.contains("status: cancelled"),
                "a stop filed before the child was submitted must win: " + text);
        verify(repository, never()).putTask(any(), anyString(), anyString(), anyString(), any());
    }

    private AgentSpawnTool remoteTool() {
        AgentSpawnTool tool =
                new AgentSpawnTool(
                        new DefaultAgentManager(
                                List.of(
                                        new SubagentEntry(
                                                "worker",
                                                "worker",
                                                rc -> worker(),
                                                SubagentDeclaration.builder()
                                                        .name("worker")
                                                        .description("worker")
                                                        .url("http://unused.invalid")
                                                        .build())),
                                null),
                        repository,
                        0);
        tool.setRemoteTransport(mock(RemoteSubagentTransport.class));
        return tool;
    }

    private static ReActAgent worker() {
        return ReActAgent.builder().name("worker").model(new MockModel("done")).build();
    }
}
