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
package io.agentscope.harness.agent.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.WorkspaceTaskRepository;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.agentscope.harness.agent.tool.TaskTool;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

class WakeupDispatcherTest {

    private WorkspaceMessageBus messageBus;
    private StubTarget target;
    private WakeupDispatcher dispatcher;

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmpDir;

    @BeforeEach
    void setUp() {
        // 50ms heartbeat: signal-driven assertions no longer wait out the 3s production tick.
        messageBus =
                new WorkspaceMessageBus(
                        new LocalFilesystem(tmpDir, true, 10), "/bus", Duration.ofMillis(50));
        target = new StubTarget();
        dispatcher = new WakeupDispatcher(messageBus, target);
    }

    @AfterEach
    void tearDown() {
        dispatcher.close();
    }

    @Test
    @DisplayName("Wakeup signal triggers drain and dispatch for idle session")
    void wakeupSignal_dispatchesIdleSession() throws Exception {
        target.addKnown("sess-wakeup-1");
        dispatcher.start();

        messageBus.enqueueWakeup("user-1", "sess-wakeup-1", "agent-main").block();

        assertTrue(
                target.awaitWakeup(1, 6, TimeUnit.SECONDS),
                "Expected runWakeup to be called within 6s");
        assertEquals(1, target.wokenSessions.size());
        assertEquals("sess-wakeup-1", target.wokenSessions.get(0));
    }

    @Test
    @DisplayName("Running session is skipped by dispatcher")
    void runningSession_skipped() throws Exception {
        target.addKnown("sess-running");
        target.markRunning("sess-running");
        dispatcher.start();

        messageBus.enqueueWakeup("user-1", "sess-running", "agent-main").block();

        // The wakeup entry is consumed by the first 50ms tick after this point (drain deletes
        // it), so a wrong dispatch can only surface within ~1-2 ticks; 300ms covers that with
        // headroom for CI contention.
        Thread.sleep(300);
        assertTrue(target.wokenSessions.isEmpty(), "Running session should not be woken");
    }

    @Test
    @DisplayName("Unknown session is skipped (runWakeup returns Mono.empty)")
    void unknownSession_skipped() throws Exception {
        dispatcher.start();

        messageBus.enqueueWakeup("user-1", "sess-unknown", "agent-main").block();

        // Same grounded window as above: first tick after enqueue decides, 300ms observes it.
        Thread.sleep(300);
        assertTrue(target.wokenSessions.isEmpty(), "Unknown session should not be woken");
    }

    @Test
    @DisplayName("Initial drain on start picks up pre-existing wakeups")
    void initialDrain_picksUpPreExisting() throws Exception {
        target.addKnown("sess-pre");

        messageBus
                .queuePush(
                        "agentscope:wakeups",
                        Map.of(
                                "userId", "user-1",
                                "sessionId", "sess-pre",
                                "agentId", "agent-main"))
                .block();

        dispatcher.start();

        assertTrue(
                target.awaitWakeup(1, 3, TimeUnit.SECONDS),
                "Pre-existing wakeup should be drained on start");
        assertEquals("sess-pre", target.wokenSessions.get(0));
    }

    @Test
    @DisplayName("Wakeup dispatch propagates the owning user id to the target")
    void wakeupDispatch_propagatesUserId() throws Exception {
        target.addKnown("sess-user");
        dispatcher.start();

        messageBus.enqueueWakeup("user-42", "sess-user", "agent-main").block();

        assertTrue(
                target.awaitWakeup(1, 6, TimeUnit.SECONDS),
                "Expected runWakeup to be called within 6s");
        assertEquals("sess-user", target.wokenSessions.get(0));
        assertEquals(
                "user-42",
                target.wokenUsers.get(0),
                "Dispatcher must forward the userId carried by the wakeup entry");
    }

    @ParameterizedTest
    @CsvSource({
        "inherit, false, false, 1",
        "true, false, false, 1",
        "false, false, false, 0",
        "true, true, false, 0",
        "true, false, true, 0"
    })
    void completionPolicyAppliesToSpawnAndSend(
            String policy, boolean suppressed, boolean running, int expectedWakeups)
            throws Exception {
        String sessionId = "parent";
        target.addKnown(sessionId);
        if (running) target.markRunning(sessionId);
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId(sessionId)
                        .userId("owner")
                        .agentState(
                                AgentState.builder().userId("owner").sessionId(sessionId).build())
                        .put(TaskRepository.SUPPRESS_COMPLETION_CALLBACK, suppressed)
                        .build();
        Boolean requested = policy.equals("inherit") ? null : Boolean.valueOf(policy);
        var workspace = new WorkspaceManager(tmpDir.resolve("workspace"));
        var repository = WorkspaceTaskRepository.forTests(workspace, "parent-agent");
        try {
            SubagentsMiddleware.wireMessageBus(repository, messageBus, "parent-agent");
            var manager =
                    new DefaultAgentManager(
                            List.of(
                                    new SubagentEntry(
                                            "worker",
                                            "Worker",
                                            rc ->
                                                    ReActAgent.builder()
                                                            .name("worker")
                                                            .model(new MockModel("child reply"))
                                                            .build())),
                            null);
            var toolkit = new Toolkit();
            toolkit.registerTool(new AgentSpawnTool(manager, repository, 0));
            Map<String, Object> background = new HashMap<>();
            background.put("timeout_seconds", 0);
            if (requested != null) background.put("wake_on_completion", requested);
            var spawn = new HashMap<>(background);
            spawn.put("agent_id", "worker");
            spawn.put("task", "first task");
            spawn.put("reusable", true);
            String first = callTool(toolkit, ctx, "agent_spawn", spawn);
            String firstTask = field(first, "task_id");
            var firstBackground = repository.getTask(ctx, sessionId, firstTask);
            assertNotNull(firstBackground);
            assertTrue(firstBackground.waitForCompletion(5000));

            var send = new HashMap<>(background);
            send.put("agent_key", field(first, "agent_key"));
            send.put("message", "follow-up task");
            String secondTask = field(callTool(toolkit, ctx, "agent_send", send), "task_id");
            var secondBackground = repository.getTask(ctx, sessionId, secondTask);
            assertNotNull(secondBackground);
            assertTrue(secondBackground.waitForCompletion(5000));

            assertEquals(2, repository.findPendingDeliveries(ctx, sessionId).size());
            var output = new TaskTool(repository);
            for (String taskId : List.of(firstTask, secondTask)) {
                var task =
                        workspace
                                .readTaskRecord(ctx, "parent-agent", sessionId, taskId)
                                .orElseThrow();
                assertEquals(requested, task.getWakeOnCompletion());
                assertTrue(
                        text(output.taskOutput(ctx, taskId, false, null)).contains("child reply"));
            }
            assertEquals(
                    suppressed ? 0 : 2,
                    messageBus.backgroundCompletions("owner", sessionId, 10).block().size());

            // Startup drains the queued completions synchronously.
            dispatcher.start();
            assertEquals(expectedWakeups, target.wokenSessions.size());
            if (running) {
                assertTrue(messageBus.hasBackgroundWakeup("owner", sessionId).block());
                target.runningSessions.remove(sessionId);
                assertTrue(target.awaitWakeup(1, 5, TimeUnit.SECONDS));
            }
        } finally {
            repository.shutdown();
        }
    }

    private static String callTool(
            Toolkit toolkit, RuntimeContext ctx, String name, Map<String, Object> input) {
        var call = ToolUseBlock.builder().id(name).name(name).input(input).build();
        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call)
                                        .runtimeContext(ctx)
                                        .build())
                        .block(Duration.ofSeconds(5));
        assertNotNull(result);
        return text(result);
    }

    private static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .findFirst()
                .orElseThrow()
                .getText();
    }

    private static String field(String response, String name) {
        return response.lines()
                .filter(line -> line.startsWith(name + ": "))
                .map(line -> line.substring(name.length() + 2))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing " + name + " in " + response));
    }

    // ------------------------------------------------------------------
    //  Test double
    // ------------------------------------------------------------------

    private static class StubTarget implements WakeupDispatcher.WakeupTarget {

        final CopyOnWriteArrayList<String> wokenSessions = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<String> wokenUsers = new CopyOnWriteArrayList<>();
        private final Set<String> runningSessions = ConcurrentHashMap.newKeySet();
        private final Set<String> knownSessions = ConcurrentHashMap.newKeySet();
        private volatile CountDownLatch wakeupLatch = new CountDownLatch(1);

        void addKnown(String sessionId) {
            knownSessions.add(sessionId);
        }

        void markRunning(String sessionId) {
            runningSessions.add(sessionId);
        }

        @Override
        public boolean isSessionRunning(String sessionId) {
            return runningSessions.contains(sessionId);
        }

        @Override
        public Mono<Msg> runWakeup(String sessionId) {
            return runWakeup(null, sessionId);
        }

        @Override
        public Mono<Msg> runWakeup(String userId, String sessionId) {
            if (!knownSessions.contains(sessionId)) {
                return Mono.empty();
            }
            wokenSessions.add(sessionId);
            wokenUsers.add(userId);
            wakeupLatch.countDown();
            return Mono.just(Msg.builder().role(MsgRole.ASSISTANT).textContent("woken").build());
        }

        boolean awaitWakeup(int expected, long timeout, TimeUnit unit) throws InterruptedException {
            wakeupLatch = new CountDownLatch(expected);
            if (wokenSessions.size() >= expected) {
                return true;
            }
            return wakeupLatch.await(timeout, unit);
        }
    }
}
