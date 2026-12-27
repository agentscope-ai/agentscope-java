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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.harness.agent.bus.BusEntry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskRunSpec;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Tag("unit")
@DisplayName("WaitAsyncResultsTool guardrails")
class WaitAsyncResultsToolTest {

    private static RuntimeContext ctx() {
        return RuntimeContext.builder().sessionId("test-session").build();
    }

    private static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .findFirst()
                .orElse("");
    }

    private static MessageBus emptyBus() {
        return new StubMessageBus(false);
    }

    private static MessageBus busWithMessages() {
        return new StubMessageBus(true);
    }

    @Test
    void barrierDoesNotDescribeEmptySuccessOrCancellationAsAnError() {
        var empty = new BackgroundTask("empty", "worker", CompletableFuture.completedFuture(null));
        var cancelled = new BackgroundTask("cancelled", "worker", new CompletableFuture<>());
        cancelled.cancel(false);
        var tool =
                new WaitAsyncResultsTool(
                        emptyBus(), new StubTaskRepository(List.of(empty, cancelled)));
        String output = text(tool.waitForResults(1, "empty,cancelled", null, ctx()));
        assertTrue(output.contains("Cancelled"));
        assertTrue(output.contains("No result."));
        assertFalse(output.contains("Error:"));
    }

    @Test
    void barrierIncludesAllLargeResults() {
        String first = "first ".repeat(8000) + "FIRST_TAIL";
        String second = "second ".repeat(8000) + "SECOND_TAIL";
        var tasks =
                List.of(
                        new BackgroundTask(
                                "first", "worker", CompletableFuture.completedFuture(first)),
                        new BackgroundTask(
                                "second", "worker", CompletableFuture.completedFuture(second)));
        var repo = new StubTaskRepository(tasks);
        var tool = new WaitAsyncResultsTool(emptyBus(), repo);
        String output = text(tool.waitForResults(1, "first,second", null, ctx()));
        assertTrue(output.contains(first));
        assertTrue(output.contains(second));
    }

    @Test
    @DisplayName("timeout_seconds > 120 is clamped — wait finishes within cap")
    void timeoutClampedToMax() throws Exception {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);
        String result = text(tool.waitForResults(600, ctx()));

        assertTrue(result.contains("Timeout after 120s"), "got: " + result);
        assertEquals(120_000, time.elapsedMillis);
    }

    @Test
    @DisplayName("null timeout uses default 60s behavior")
    void nullTimeoutUsesDefault() throws Exception {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);
        String result = text(tool.waitForResults(null, ctx()));

        assertTrue(result.contains("Timeout after 60s"), "got: " + result);
        assertEquals(60_000, time.elapsedMillis);
    }

    @Test
    void shortTimeoutDoesNotSleepBeyondRemainingBudget() {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);

        assertTrue(text(tool.waitForResults(1, ctx())).contains("Timeout after 1s"));
        assertEquals(1_000, time.elapsedMillis);
    }

    @Test
    void interruptedPollPreservesInterruptAndDoesNotConsumeEmptyWaitBudget() {
        VirtualTime time = new VirtualTime();
        AtomicBoolean interruptNextSleep = new AtomicBoolean(true);
        WaitAsyncResultsTool tool =
                new WaitAsyncResultsTool(
                        emptyBus(),
                        null,
                        () -> time.elapsedMillis,
                        millis -> {
                            if (interruptNextSleep.getAndSet(false)) {
                                throw new InterruptedException("canceled wait");
                            }
                            time.advance(millis);
                        });
        assertFalse(Thread.currentThread().isInterrupted());
        try {
            ToolResultBlock result = tool.waitForResults(1, ctx());
            assertEquals(ToolResultState.INTERRUPTED, result.getState());
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, time.elapsedMillis);
        } finally {
            Thread.interrupted();
        }
        assertTrue(text(tool.waitForResults(1, ctx())).contains("empty wait 1/2"));
    }

    @Test
    @DisplayName("real polling stops on thread interruption")
    void realPollingWaitStopsOnThreadInterruption() throws Exception {
        CountDownLatch polled = new CountDownLatch(1);
        MessageBus bus =
                new StubMessageBus(false) {
                    @Override
                    public Mono<Boolean> queuePeek(String key) {
                        polled.countDown();
                        return Mono.just(false);
                    }
                };
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(bus);
        AtomicReference<ToolResultBlock> result = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread waiter =
                new Thread(
                        () -> {
                            result.set(tool.waitForResults(null, ctx()));
                            interrupted.set(Thread.currentThread().isInterrupted());
                        },
                        "wait-async-interruption-test");
        waiter.setDaemon(true);
        try {
            waiter.start();
            assertTrue(polled.await(5, TimeUnit.SECONDS), "wait loop did not start");
            waiter.interrupt();
            waiter.join(5_000);
            assertFalse(waiter.isAlive(), "interruption must terminate the real wait");
            assertEquals(ToolResultState.INTERRUPTED, result.get().getState());
            assertTrue(interrupted.get());
        } finally {
            waiter.interrupt();
            waiter.join(5_000);
        }
    }

    @Test
    @DisplayName("consecutive empty waits are rejected after budget exhausted")
    void consecutiveEmptyWaitsRejected() throws Exception {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);

        // First empty wait — allowed
        String r1 = text(tool.waitForResults(1, ctx()));
        assertTrue(r1.contains("Timeout"), "first wait should timeout normally");
        assertTrue(r1.contains("1/2"), "should show 1/2 empty waits");

        // Second empty wait — allowed
        String r2 = text(tool.waitForResults(1, ctx()));
        assertTrue(r2.contains("Timeout"), "second wait should timeout normally");
        assertTrue(r2.contains("2/2"), "should show 2/2 empty waits");

        // Third empty wait — rejected immediately
        long start = time.elapsedMillis;
        String r3 = text(tool.waitForResults(1, ctx()));
        long elapsed = time.elapsedMillis - start;

        assertTrue(r3.contains("Wait budget exhausted"), "third wait should be rejected");
        assertTrue(r3.contains("task_list"), "should suggest task_list alternative");
        assertTrue(r3.contains("task_output"), "should suggest task_output alternative");
        assertEquals(0, elapsed, "rejected call must not perform a polling sleep");
        assertEquals(2_000, time.elapsedMillis);
    }

    @Test
    @DisplayName("budget exhausted but inbox has results → returns success and resets counter")
    void budgetExhaustedButResultsArrivedRecovers() throws Exception {
        AtomicBoolean hasMessages = new AtomicBoolean(false);
        MessageBus toggleBus = new StubMessageBus(hasMessages);
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(toggleBus, null);

        // Exhaust the budget with 2 empty waits
        tool.waitForResults(1, ctx());
        tool.waitForResults(1, ctx());

        // Results arrive after budget exhausted
        hasMessages.set(true);
        String result = text(tool.waitForResults(1, ctx()));
        assertTrue(
                result.contains("Async results have arrived"),
                "should return success when inbox has messages, got: " + result);
        assertTrue(
                result.contains("inbox-any"),
                "legacy path should label inbox-any mode, got: " + result);

        // Counter should be reset — further empty waits allowed again
        hasMessages.set(false);
        String r4 = text(tool.waitForResults(1, ctx()));
        assertTrue(r4.contains("Timeout"), "should be allowed to wait again after reset");
        assertTrue(r4.contains("1/2"), "counter should restart from 1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unrelatedCompletionDoesNotSatisfyBarrierAfterTwoTimeouts(boolean waitAll) {
        var a = new CompletableFuture<String>();
        var b = new CompletableFuture<String>();
        var repo =
                new StubTaskRepository(
                        List.of(
                                new BackgroundTask("A", "agent-a", a),
                                new BackgroundTask("B", "agent-b", b)));
        var hasMessages = new AtomicBoolean(false);
        var time = new VirtualTime();
        var tool = time.tool(new StubMessageBus(hasMessages), repo);
        String taskIds = waitAll ? null : "A";

        assertTrue(
                text(tool.waitForResults(1, taskIds, waitAll, ctx())).contains("empty wait 1/2"));
        assertTrue(
                text(tool.waitForResults(1, taskIds, waitAll, ctx())).contains("empty wait 2/2"));

        b.complete("result-b");
        hasMessages.set(true);
        String pending = text(tool.waitForResults(1, taskIds, waitAll, ctx()));
        assertFalse(pending.contains("inbox-any"), pending);
        assertTrue(pending.contains("Wait budget exhausted"), pending);
        assertTrue(pending.contains("not all terminal yet"), pending);
        assertEquals(2_000, time.elapsedMillis);

        hasMessages.set(false);
        String stillPending = text(tool.waitForResults(1, taskIds, waitAll, ctx()));
        assertTrue(stillPending.contains("Wait budget exhausted"), stillPending);
        assertEquals(2_000, time.elapsedMillis);

        a.complete("result-a");
        String completed = text(tool.waitForResults(1, "A", null, ctx()));
        assertTrue(completed.contains("task_id: A"), completed);
        assertTrue(completed.contains("result-a"), completed);
    }

    @Test
    @DisplayName("counter resets when results arrive")
    void counterResetsOnSuccess() throws Exception {
        AtomicBoolean hasMessages = new AtomicBoolean(false);
        MessageBus toggleBus = new StubMessageBus(hasMessages);

        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(toggleBus, null);

        // First call — empty, timeout
        String r1 = text(tool.waitForResults(1, ctx()));
        assertTrue(r1.contains("Timeout"));

        // Second call — results arrive
        hasMessages.set(true);
        String r2 = text(tool.waitForResults(1, ctx()));
        assertTrue(r2.contains("Async results have arrived"), "should find results");

        // Counter should be reset — can wait again
        hasMessages.set(false);
        String r3 = text(tool.waitForResults(1, ctx()));
        assertTrue(r3.contains("Timeout"), "should be allowed to wait again after reset");
        assertTrue(r3.contains("1/2"), "counter should restart from 1");
    }

    @Test
    @DisplayName("no session context returns error")
    void noSessionReturnsError() throws Exception {
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus());
        ToolResultBlock result = tool.waitForResults(10, null);
        assertTrue(text(result).contains("Cannot wait"));
        assertEquals(ToolResultState.ERROR, result.getState());
    }

    @Test
    @DisplayName("timeout message suggests non-blocking alternatives, not retry")
    void timeoutMessageDoesNotEncourageRetry() throws Exception {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);
        String result = text(tool.waitForResults(1, ctx()));

        assertFalse(result.contains("try waiting again"), "should not encourage retry");
        assertTrue(result.contains("task_list"), "should suggest task_list");
        assertTrue(result.contains("task_output"), "should suggest task_output");
    }

    @Test
    @DisplayName("all tasks terminal + inbox empty → returns immediately without blocking")
    void allTasksTerminalReturnsImmediately() throws Exception {
        CompletableFuture<String> done = CompletableFuture.completedFuture("ok");
        BackgroundTask completed = new BackgroundTask("t1", "agent-1", done);

        CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("boom"));
        BackgroundTask failedTask = new BackgroundTask("t2", "agent-2", failed);

        TaskRepository repo = new StubTaskRepository(List.of(completed, failedTask));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo);

        long start = System.currentTimeMillis();
        ToolResultBlock result = tool.waitForResults(120, ctx());
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(
                text(result).contains("All background tasks have completed"),
                "should indicate all tasks done, got: " + text(result));
        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(elapsed < 2_000, "should return immediately, took: " + elapsed + "ms");
    }

    @Test
    @Timeout(5)
    @DisplayName("ordinary tool timeout does not cut short the managed async wait")
    void managedWaitIsNotCutShortByOrdinaryToolTimeout() {
        BackgroundTask task =
                new BackgroundTask(
                        "late",
                        "agent",
                        CompletableFuture.supplyAsync(
                                () -> "late result",
                                CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS)));
        TaskRepository repo = new StubTaskRepository(List.of(task));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo, 20L);
        Toolkit toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .executionConfig(
                                        ExecutionConfig.builder()
                                                .timeout(Duration.ofMillis(20))
                                                .build())
                                .build());
        toolkit.registerTool(tool);
        Map<String, Object> input =
                Map.of("timeout_seconds", 1, "task_ids", "late", "wait_all", false);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("wait-async-results")
                        .name("wait_async_results")
                        .input(input)
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .input(input)
                                        .runtimeContext(ctx())
                                        .build())
                        .block(Duration.ofSeconds(4));

        String output = text(result);
        assertTrue(output.contains("late result"), "got: " + output);
    }

    @Test
    @DisplayName("cancelled task barrier returns INTERRUPTED")
    void cancelledTaskBarrierIsInterrupted() {
        CompletableFuture<String> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);
        BackgroundTask task = new BackgroundTask("t1", "agent-1", cancelled);
        TaskRepository repo = new StubTaskRepository(List.of(task));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo);

        ToolResultBlock result = tool.waitForResults(1, "t1", null, ctx());

        assertEquals(ToolResultState.INTERRUPTED, result.getState());
        assertTrue(text(result).contains("status: Cancelled"));
    }

    @Test
    @DisplayName("some tasks still running → proceeds to wait normally")
    void nonTerminalTasksProcedsToWait() throws Exception {
        CompletableFuture<String> running = new CompletableFuture<>();
        BackgroundTask runningTask = new BackgroundTask("t1", "agent-1", running);

        TaskRepository repo = new StubTaskRepository(List.of(runningTask));
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), repo);

        String result = text(tool.waitForResults(1, ctx()));
        assertTrue(result.contains("Timeout"), "should proceed to wait and timeout");
    }

    @Test
    @DisplayName("task_ids waits until all listed tasks are terminal")
    void taskIdsWaitUntilAllListedTasksTerminal() throws Exception {
        CompletableFuture<String> t1 = new CompletableFuture<>();
        CompletableFuture<String> t2 = new CompletableFuture<>();
        TaskRepository repo =
                new StubTaskRepository(
                        List.of(
                                new BackgroundTask("t1", "agent-1", t1),
                                new BackgroundTask("t2", "agent-2", t2)));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo, 50L);

        Thread completer =
                new Thread(
                        () -> {
                            sleep(150);
                            t1.complete("one");
                            sleep(150);
                            t2.complete("two");
                        });
        completer.start();

        String result = text(tool.waitForResults(2, " t1, t2 ", null, ctx()));
        completer.join();

        assertTrue(
                result.contains("All requested background tasks are terminal"),
                "should complete barrier after both tasks finish, got: " + result);
        assertTrue(result.contains("task_id: t1"), "should embed t1, got: " + result);
        assertTrue(result.contains("task_id: t2"), "should embed t2, got: " + result);
        assertTrue(result.contains("one"), "should embed t1 result, got: " + result);
        assertTrue(result.contains("two"), "should embed t2 result, got: " + result);
    }

    @Test
    @DisplayName("task_ids timeout if any listed task remains running")
    void taskIdsTimeoutWhenAnyListedTaskStillRunning() throws Exception {
        CompletableFuture<String> completed = CompletableFuture.completedFuture("done");
        CompletableFuture<String> running = new CompletableFuture<>();
        TaskRepository repo =
                new StubTaskRepository(
                        List.of(
                                new BackgroundTask("t1", "agent-1", completed),
                                new BackgroundTask("t2", "agent-2", running)));
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), repo);

        String result = text(tool.waitForResults(1, "t1,t2", null, ctx()));

        assertTrue(result.contains("Timeout"), "should timeout while t2 is running");
        assertTrue(
                result.contains("not all terminal yet"),
                "should explain barrier condition, got: " + result);
        assertEquals(1_000, time.elapsedMillis);
    }

    @Test
    @DisplayName("task_ids rejects unknown task ids")
    void taskIdsRejectsUnknownTaskIds() throws Exception {
        TaskRepository repo =
                new StubTaskRepository(
                        List.of(
                                new BackgroundTask(
                                        "t1",
                                        "agent-1",
                                        CompletableFuture.completedFuture("done"))));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo);

        ToolResultBlock result = tool.waitForResults(120, "t1,missing", null, ctx());
        String text = text(result);

        assertTrue(text.contains("unknown task_ids"), "got: " + text);
        assertTrue(text.contains("missing"), "should report the missing id, got: " + text);
        assertEquals(ToolResultState.ERROR, result.getState());
    }

    @Test
    @DisplayName("wait_all=true waits for snapshot of current non-terminal tasks")
    void waitAllWaitsForCurrentNonTerminalSnapshot() throws Exception {
        CompletableFuture<String> running = new CompletableFuture<>();
        MutableTaskRepository repo =
                new MutableTaskRepository(List.of(new BackgroundTask("t1", "agent-1", running)));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo, 50L);

        Thread completer =
                new Thread(
                        () -> {
                            sleep(150);
                            repo.add(
                                    new BackgroundTask("t2", "agent-2", new CompletableFuture<>()));
                            running.complete("done");
                        });
        completer.start();

        String result = text(tool.waitForResults(2, null, true, ctx()));
        completer.join();

        assertTrue(
                result.contains("All requested background tasks are terminal"),
                "wait_all should use the initial snapshot and ignore later tasks, got: " + result);
        assertTrue(result.contains("task_id: t1"), "should embed t1, got: " + result);
        assertTrue(result.contains("done"), "should embed t1 result, got: " + result);
        assertFalse(
                result.contains("task_id: t2"),
                "should not wait for or embed later-started t2, got: " + result);
    }

    @Test
    @DisplayName("wait_all=true with empty snapshot returns immediately")
    void waitAllEmptySnapshotReturnsImmediately() throws Exception {
        WaitAsyncResultsTool tool =
                new WaitAsyncResultsTool(emptyBus(), new StubTaskRepository(List.of()));

        long start = System.currentTimeMillis();
        String result = text(tool.waitForResults(120, null, true, ctx()));
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(result.contains("No running background tasks"), "got: " + result);
        assertTrue(elapsed < 2_000, "should return immediately, took: " + elapsed + "ms");
    }

    @Test
    @DisplayName("barrier embeds results and marks tasks delivered")
    void barrierEmbedsResultsAndMarksDelivered() throws Exception {
        CompletableFuture<String> done = CompletableFuture.completedFuture("payload-a");
        BackgroundTask task = new BackgroundTask("t1", "agent-1", done);
        TrackingTaskRepository repo = new TrackingTaskRepository(List.of(task));
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), repo);

        String result = text(tool.waitForResults(1, "t1", null, ctx()));

        assertTrue(result.contains("Results are included below"), "got: " + result);
        assertTrue(result.contains("payload-a"), "got: " + result);
        assertTrue(repo.delivered.contains("t1"), "should mark delivered to avoid duplicate push");
    }

    @Test
    @DisplayName("barrier mode requires TaskRepository")
    void barrierModeRequiresTaskRepository() throws Exception {
        WaitAsyncResultsTool tool = new WaitAsyncResultsTool(emptyBus(), null);

        String result = text(tool.waitForResults(1, "t1", null, ctx()));

        assertTrue(result.contains("task repository is unavailable"), "got: " + result);
    }

    @Test
    @DisplayName("no TaskRepository (null) → falls through to normal wait")
    void nullTaskRepositoryFallsThrough() throws Exception {
        VirtualTime time = new VirtualTime();
        WaitAsyncResultsTool tool = time.tool(emptyBus(), null);
        String result = text(tool.waitForResults(1, ctx()));
        assertTrue(result.contains("Timeout"), "should proceed to wait and timeout");
    }

    private static final class VirtualTime {
        private long elapsedMillis;

        WaitAsyncResultsTool tool(MessageBus bus, TaskRepository repository) {
            return new WaitAsyncResultsTool(bus, repository, () -> elapsedMillis, this::advance);
        }

        void advance(long millis) {
            assertTrue(millis > 0, "polling must make progress");
            elapsedMillis += millis;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static class StubMessageBus implements MessageBus {

        private final AtomicBoolean hasMessages;

        StubMessageBus(boolean hasMessages) {
            this.hasMessages = new AtomicBoolean(hasMessages);
        }

        StubMessageBus(AtomicBoolean hasMessages) {
            this.hasMessages = hasMessages;
        }

        @Override
        public Mono<String> queuePush(String key, Map<String, Object> payload) {
            return Mono.just("");
        }

        @Override
        public Mono<List<BusEntry>> queueDrain(String key, int maxCount) {
            return Mono.just(List.of());
        }

        @Override
        public Mono<Void> queueDelete(String key) {
            return Mono.empty();
        }

        @Override
        public Mono<Boolean> queuePeek(String key) {
            return Mono.just(hasMessages.get());
        }

        @Override
        public Mono<String> logAppend(String key, Map<String, Object> payload, int maxLen) {
            return Mono.just("");
        }

        @Override
        public Mono<List<BusEntry>> logRead(String key, String since, int maxCount) {
            return Mono.just(List.of());
        }

        @Override
        public Mono<Void> logTrim(String key) {
            return Mono.empty();
        }

        @Override
        public Mono<Void> publish(String key, Map<String, Object> payload) {
            return Mono.empty();
        }

        @Override
        public Flux<Map<String, Object>> subscribe(String key) {
            return Flux.empty();
        }
    }

    private static class StubTaskRepository implements TaskRepository {

        protected final List<BackgroundTask> tasks;

        StubTaskRepository(List<BackgroundTask> tasks) {
            this.tasks = tasks;
        }

        @Override
        public BackgroundTask getTask(RuntimeContext rc, String sessionId, String taskId) {
            return tasks.stream()
                    .filter(t -> t.getTaskId().equals(taskId))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public BackgroundTask putTask(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                TaskRunSpec spec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<BackgroundTask> listTasks(
                RuntimeContext rc, String sessionId, TaskStatus filter) {
            if (filter == null) {
                return tasks;
            }
            return tasks.stream().filter(t -> t.getTaskStatus() == filter).toList();
        }

        @Override
        public boolean cancelTask(RuntimeContext rc, String sessionId, String taskId) {
            return false;
        }
    }

    /**
     * The completer thread appends while the tool thread polls this list from {@code getTask()}, so
     * a plain {@link ArrayList} threw ConcurrentModificationException in #4471 (2026-11-28), #4395
     * and main run 46441604698 (both 2026-11-30), all windows-latest.
     */
    private static class MutableTaskRepository extends StubTaskRepository {

        MutableTaskRepository(List<BackgroundTask> tasks) {
            super(new CopyOnWriteArrayList<>(tasks));
        }

        void add(BackgroundTask task) {
            tasks.add(task);
        }
    }

    private static class TrackingTaskRepository extends StubTaskRepository {

        final List<String> delivered = new ArrayList<>();

        TrackingTaskRepository(List<BackgroundTask> tasks) {
            super(tasks);
        }

        @Override
        public void markDelivered(RuntimeContext rc, String sessionId, String taskId) {
            delivered.add(taskId);
        }
    }

    @Test
    void emptyRepositoryDoesNotClaimWorkIsRunningOrCompleted() throws Exception {
        String result =
                text(
                        new WaitAsyncResultsTool(emptyBus(), new StubTaskRepository(List.of()))
                                .waitForResults(120, ctx()));
        assertTrue(result.contains("status: no_tasks"));
        assertFalse(result.contains("have completed"));
    }
}
