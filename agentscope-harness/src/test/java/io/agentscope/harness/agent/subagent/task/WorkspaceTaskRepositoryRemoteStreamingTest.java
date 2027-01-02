/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.subagent.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import io.agentscope.harness.agent.subagent.protocol.RemoteConfirmDecision;
import io.agentscope.harness.agent.subagent.protocol.RemotePendingConfirm;
import io.agentscope.harness.agent.tool.TaskTool;
import io.agentscope.harness.agent.tool.WaitAsyncResultsTool;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.Closeable;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Remote polling + HITL awaiting_confirm toggle for {@link WorkspaceTaskRepository}, using a fake
 * {@link RemoteSubagentTransport} injected via {@link WorkspaceTaskRepository#setTransport}.
 */
class WorkspaceTaskRepositoryRemoteStreamingTest {

    @TempDir Path tempDir;

    private WorkspaceManager workspaceManager;
    private WorkspaceTaskRepository repo;

    @BeforeEach
    void setUp() {
        workspaceManager = new WorkspaceManager(tempDir);
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");
    }

    @AfterEach
    void tearDown() {
        if (repo != null) {
            repo.shutdown();
        }
    }

    @Test
    void remoteFailureDeliversStatusAndError() throws Exception {
        RemoteSubagentTransport transport = mock(RemoteSubagentTransport.class);
        when(transport.getStatus(any(), anyString()))
                .thenReturn(new RemoteTaskStatus("failed", "remote execution error"));
        repo.setTransport(transport);
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, agentId, sessionId, status, result, error, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId, agentId, status, result, error, null)));
        repo.putTask(
                RuntimeContext.empty(),
                "remote-failure",
                "remote-worker",
                "remote-session",
                new TaskRunSpec.RemoteTaskRunSpec(
                        "http://remote.test",
                        Map.of(),
                        "remote-worker",
                        "do work",
                        RemoteSubmitContext.empty()));
        TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.FAILED, delivery.status());
        assertEquals("remote execution error", delivery.errorMessage());
        assertNull(delivery.result());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancelled", "canceled"})
    void remoteCancellationReachesTheSubmittedHandleAndTools(String status) throws Exception {
        var transport = mock(RemoteSubagentTransport.class);
        when(transport.getStatus(any(), anyString()))
                .thenReturn(new RemoteTaskStatus(status, null));
        repo.setTransport(transport);
        var ctx = RuntimeContext.builder().sessionId("session").build();
        var task = repo.putTask(ctx, "job", "worker", "session", remoteSpec());

        // Synchronous agent_spawn waits on this original handle without calling getTask again.
        assertTrue(task.waitForCompletion(5000));
        assertEquals(TaskStatus.CANCELLED, task.getTaskStatus());
        assertEquals(
                TaskStatus.CANCELLED, repo.findPendingDeliveries(ctx, "session").get(0).status());
        assertEquals(
                ToolResultState.INTERRUPTED,
                new TaskTool(repo).taskOutput(ctx, "job", false, null).getState());
        var barrier = new WaitAsyncResultsTool(mock(MessageBus.class), repo);
        assertEquals(
                ToolResultState.INTERRUPTED,
                barrier.waitForResults(1, "job", false, ctx).getState());
        verify(transport, never()).cancel(any(), anyString());
    }

    @Test
    void reattachedHandleIsCancelledWhenTheRemoteWorkerCancels() throws Exception {
        var ctx = RuntimeContext.empty();
        var record = new TaskRecord("job", "worker", "test-agent", "session", null);
        record.setStatus(TaskStatus.RUNNING);
        record.setTransportType("agent-protocol");
        record.setRemoteBaseUrl("http://remote.test");
        workspaceManager.writeTaskRecord(ctx, "test-agent", "session", record);
        var transport = mock(RemoteSubagentTransport.class);
        when(transport.getStatus(any(), anyString()))
                .thenReturn(new RemoteTaskStatus("cancelled", null));
        repo.setTransport(transport);

        var task = repo.getTask(ctx, "session", "job");
        var completion = new CompletableFuture<Throwable>();
        task.whenComplete((result, error) -> completion.complete(error));
        assertInstanceOf(CancellationException.class, completion.get(5, TimeUnit.SECONDS));
        assertEquals(TaskStatus.CANCELLED, task.getTaskStatus());
        verify(transport, never()).submit(any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void remoteSuccessWithNullOutputStillCompletesNormally() throws Exception {
        var transport = mock(RemoteSubagentTransport.class);
        when(transport.getStatus(any(), anyString()))
                .thenReturn(new RemoteTaskStatus("success", null));
        when(transport.waitForResult(any(), anyString(), anyLong())).thenReturn(null);
        repo.setTransport(transport);

        var task = repo.putTask(RuntimeContext.empty(), "job", "worker", "session", remoteSpec());
        assertTrue(task.waitForCompletion(5000));
        assertEquals(TaskStatus.COMPLETED, task.getTaskStatus());
        assertNull(task.getResult());
    }

    private static TaskRunSpec.RemoteTaskRunSpec remoteSpec() {
        return new TaskRunSpec.RemoteTaskRunSpec("http://remote.test", Map.of(), "worker", "go");
    }

    @Test
    void remoteTask_togglesAwaitingConfirm_thenFiresCompletionOnSuccess() throws Exception {
        AtomicInteger statusCalls = new AtomicInteger();
        List<Boolean> awaitingSnapshots = new CopyOnWriteArrayList<>();
        FakeTransport transport = new FakeTransport(statusCalls, 2);
        repo.setTransport(transport);
        repo.setAwaitingConfirmPollMs(50);

        AtomicReference<String> completedResult = new AtomicReference<>();
        repo.setCompletionCallback(
                (rc, taskId, subAgentId, sessionId, result) -> completedResult.set(result));

        String session = "sess-remote";
        String taskId = "task-remote-hitl";

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "remote-worker",
                session,
                new TaskRunSpec.RemoteTaskRunSpec(
                        "http://remote.test",
                        Map.of(),
                        "remote-worker",
                        "do work",
                        RemoteSubmitContext.empty()));

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    if (r.isPresent() && r.get().isAwaitingConfirm()) {
                        awaitingSnapshots.add(true);
                    }
                    return r.isPresent() && r.get().getStatus().isTerminal();
                });

        Optional<TaskRecord> finalRecord =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(finalRecord.isPresent());
        assertEquals(TaskStatus.COMPLETED, finalRecord.get().getStatus());
        assertEquals("remote-ok", finalRecord.get().getResult());
        assertFalse(finalRecord.get().isAwaitingConfirm());
        assertTrue(
                !awaitingSnapshots.isEmpty() || statusCalls.get() >= 2,
                "expected at least one awaiting_confirm poll before success");
        // The poller persists the terminal record before firing the completion callback; the
        // terminal record can be observed in the gap between those two steps, so wait for the
        // callback to land instead of asserting it has already run.
        awaitCondition(() -> completedResult.get() != null);
        assertEquals("remote-ok", completedResult.get());
        assertTrue(transport.submitCalled);
    }

    @Test
    void awaitingConfirm_doesNotRewriteWorkspaceEveryPoll() throws Exception {
        CountingWorkspaceManager countingWm = new CountingWorkspaceManager(tempDir);
        repo.shutdown();
        workspaceManager = countingWm;
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");

        AtomicInteger statusCalls = new AtomicInteger();
        // Stay in awaiting_confirm for several polls so a naive rewrite-every-poll would write
        // often.
        FakeTransport transport = new FakeTransport(statusCalls, 5);
        repo.setTransport(transport);
        repo.setAwaitingConfirmPollMs(50);

        String session = "sess-no-rewrite";
        String taskId = "task-no-rewrite";
        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "remote-worker",
                session,
                new TaskRunSpec.RemoteTaskRunSpec(
                        "http://remote.test",
                        Map.of(),
                        "remote-worker",
                        "do work",
                        RemoteSubmitContext.empty()));

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    return r.isPresent() && r.get().getStatus().isTerminal();
                });

        assertTrue(statusCalls.get() >= 5, "expected multiple awaiting_confirm polls");
        // PENDING persist + RUNNING + enter awaiting_confirm + leave awaiting + COMPLETED.
        // Without the noop, five awaiting polls would add four extra writes (9 total).
        assertEquals(
                5,
                countingWm.writeCount.get(),
                "awaiting_confirm polls with unchanged pending must not re-persist");
    }

    private static void awaitCondition(Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Condition not met within 10 seconds");
            }
            Thread.sleep(50);
        }
    }

    @ParameterizedTest
    @CsvSource({"inherit, false, 1", "true, false, 1", "false, false, 0", "true, true, 0"})
    void resumedRemoteTaskHonorsPersistedCompletionPolicy(
            String policy, boolean suppressed, int expectedWakeups) throws Exception {
        RuntimeContext context = RuntimeContext.empty();
        String session = "sess-resumed";
        String taskId = "task-resumed";
        var record = new TaskRecord(taskId, "worker", "test-agent", session, null);
        record.setStatus(TaskStatus.RUNNING);
        record.setTransportType("agent-protocol");
        record.setRemoteBaseUrl("http://remote.test");
        if (!policy.equals("inherit")) record.setWakeOnCompletion(Boolean.valueOf(policy));
        if (suppressed) record.setCompletionCallbackSuppressed(true);
        workspaceManager.writeTaskRecord(context, "test-agent", session, record);

        FakeTransport transport = new FakeTransport(new AtomicInteger(), 0);
        repo.setTransport(transport);
        try (var bus = new WorkspaceMessageBus(new LocalFilesystem(tempDir, true, 10), "/bus")) {
            SubagentsMiddleware.wireMessageBus(repo, bus, "test-agent");
            BackgroundTask resumed = repo.getTask(context, session, taskId);
            assertTrue(resumed.waitForCompletion(5000));
            assertEquals("remote-ok", resumed.getResult());
            assertFalse(transport.submitCalled);
            if (!suppressed)
                awaitCondition(
                        () -> !bus.backgroundCompletions(null, session, 10).block().isEmpty());
            assertEquals(expectedWakeups, bus.backgroundWakeups().block().size());
            assertEquals(
                    suppressed ? 0 : 1,
                    bus.backgroundCompletions(null, session, 10).block().size());
            assertEquals("remote-ok", repo.findPendingDeliveries(context, session).get(0).result());
        }
    }

    @FunctionalInterface
    private interface Condition {
        boolean get() throws Exception;
    }

    private static final class CountingWorkspaceManager extends WorkspaceManager {
        private final AtomicInteger writeCount = new AtomicInteger();

        CountingWorkspaceManager(Path workspace) {
            super(workspace);
        }

        @Override
        public void writeTaskRecord(
                RuntimeContext rc, String agentId, String sessionId, TaskRecord record) {
            writeCount.incrementAndGet();
            super.writeTaskRecord(rc, agentId, sessionId, record);
        }
    }

    /** Returns awaiting_confirm for {@code awaitingPolls} status calls, then success. */
    private static final class FakeTransport implements RemoteSubagentTransport {
        private final AtomicInteger statusCalls;
        private final int awaitingPolls;
        volatile boolean submitCalled;

        FakeTransport(AtomicInteger statusCalls, int awaitingPolls) {
            this.statusCalls = statusCalls;
            this.awaitingPolls = awaitingPolls;
        }

        @Override
        public String transportType() {
            return "agent-protocol";
        }

        @Override
        public void submit(
                RemoteTarget target,
                String taskId,
                String agentId,
                String input,
                RemoteSubmitContext context) {
            submitCalled = true;
        }

        @Override
        public RemoteTaskStatus getStatus(RemoteTarget target, String taskId) {
            int n = statusCalls.incrementAndGet();
            if (n <= awaitingPolls) {
                return new RemoteTaskStatus(
                        "awaiting_confirm",
                        null,
                        List.of(new RemotePendingConfirm("tc1", "bash", "{\"cmd\":\"ls\"}")));
            }
            return new RemoteTaskStatus("success", null);
        }

        @Override
        public String waitForResult(RemoteTarget target, String taskId, long timeoutSeconds) {
            return "remote-ok";
        }

        @Override
        public void cancel(RemoteTarget target, String taskId) {}

        @Override
        public void resume(
                RemoteTarget target, String taskId, List<RemoteConfirmDecision> decisions) {}

        @Override
        public Closeable streamEvents(
                RemoteTarget target,
                String taskId,
                long fromSeq,
                Consumer<RemoteAgentEvent> consumer) {
            return () -> {};
        }
    }
}
