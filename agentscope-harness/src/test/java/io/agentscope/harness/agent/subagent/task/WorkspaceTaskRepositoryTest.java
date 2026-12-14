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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.coordination.PeriodicGate;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

/**
 * Tests for {@link WorkspaceTaskRepository}:
 *
 * <ul>
 *   <li>Workspace write on task creation and completion
 *   <li>Cross-node fallback: no local future → read terminal state from workspace
 *   <li>AgentStateStore-scope isolation: different sessionIds are independent
 *   <li>Cancel coordination: cancelRequested flag persisted to workspace
 *   <li>Compaction simulation: task_list reads from workspace even after localTasks cleared
 *   <li>Terminal status never overridden by RUNNING overlay
 *   <li>Mode 1: RemoteFilesystemSpec routes include tasks path
 * </ul>
 */
class WorkspaceTaskRepositoryTest {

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
        repo.shutdown();
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    /** Polls until the condition is true or 5 seconds elapses. */
    private static void awaitCondition(ConditionSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Condition not met within 5 seconds");
            }
            Thread.sleep(50);
        }
    }

    @FunctionalInterface
    interface ConditionSupplier {
        boolean get() throws Exception;
    }

    // ------------------------------------------------------------------
    //  Basic workspace write
    // ------------------------------------------------------------------

    @Test
    @DisplayName("putTask writes TaskRecord to workspace with COMPLETED status on success")
    void putTask_writesRecordToWorkspace() throws Exception {
        String session = "sess-1";
        String taskId = "task-write-test";
        AtomicBoolean executed = new AtomicBoolean(false);

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "sub-agent-x",
                session,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            executed.set(true);
                            return "done";
                        }));

        awaitCondition(
                () -> {
                    BackgroundTask t = repo.getTask(RuntimeContext.empty(), session, taskId);
                    return t != null && t.getTaskStatus().isTerminal();
                });

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(TaskStatus.COMPLETED, record.get().getStatus());
        assertEquals("done", record.get().getResult());
        assertTrue(executed.get());
    }

    @Test
    @DisplayName("putTask writes FAILED status when task throws")
    void putTask_writesFailedOnException() throws Exception {
        String session = "sess-fail";
        String taskId = "task-fail-test";

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "sub-agent-fail",
                session,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            throw new RuntimeException("intentional failure");
                        }));

        awaitCondition(
                () -> {
                    BackgroundTask t = repo.getTask(RuntimeContext.empty(), session, taskId);
                    return t != null && t.getTaskStatus().isTerminal();
                });

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    return r.isPresent() && r.get().getStatus().isTerminal();
                });

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(TaskStatus.FAILED, record.get().getStatus());
        assertTrue(record.get().getErrorMessage().contains("intentional failure"));
    }

    @Test
    @DisplayName("completion callback receives FAILED status and error message when task throws")
    void completionCallback_receivesFailedStatusAndError() throws Exception {
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, subAgentId, sessionId, status, result, errorMessage, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId,
                                                subAgentId,
                                                status,
                                                result,
                                                errorMessage,
                                                null)));

        repo.putTask(
                RuntimeContext.empty(),
                "task-callback-fail",
                "sub-agent-fail",
                "sess-callback",
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            throw new RuntimeException("callback failure detail");
                        }));

        TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.FAILED, delivery.status());
        assertNull(delivery.result());
        assertEquals("callback failure detail", delivery.errorMessage());
    }

    @Test
    @DisplayName("completion callback receives COMPLETED status and result on success")
    void completionCallback_receivesCompletedStatusAndResult() throws Exception {
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, subAgentId, sessionId, status, result, errorMessage, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId,
                                                subAgentId,
                                                status,
                                                result,
                                                errorMessage,
                                                null)));

        repo.putTask(
                RuntimeContext.empty(),
                "task-callback-ok",
                "sub-agent-ok",
                "sess-callback",
                new TaskRunSpec.LocalTaskRunSpec(() -> "delivered"));

        TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.COMPLETED, delivery.status());
        assertEquals("delivered", delivery.result());
        assertNull(delivery.errorMessage());
    }

    @Test
    void legacyCallbackReceivesSuccessAndFailure() throws Exception {
        CompletableFuture<String> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (rc, taskId, subAgentId, sessionId, result) -> callback.complete(result));
        repo.putTask(
                RuntimeContext.empty(),
                "legacy-success",
                "worker",
                "session",
                new TaskRunSpec.LocalTaskRunSpec(() -> "legacy result"));
        assertEquals("legacy result", callback.get(5, TimeUnit.SECONDS));

        CompletableFuture<String> failure = new CompletableFuture<>();
        repo.setCompletionCallback(
                (rc, taskId, subAgentId, sessionId, result) -> failure.complete(result));
        repo.putTask(
                RuntimeContext.empty(),
                "legacy-failure",
                "worker",
                "session",
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            throw new IllegalStateException("legacy error");
                        }));
        assertNull(failure.get(5, TimeUnit.SECONDS));
    }

    @Test
    void callbacksCompiledAgainstFiveArgumentApiRemainBinaryCompatible() throws Exception {
        Path source = Files.createDirectories(tempDir.resolve("legacy-source"));
        Path output = Files.createDirectories(tempDir.resolve("legacy-classes"));
        Path api = source.resolve("TaskRepository.java");
        Files.writeString(
                api,
                """
                package io.agentscope.harness.agent.subagent.task;
                import io.agentscope.core.agent.RuntimeContext;
                public interface TaskRepository {
                    @FunctionalInterface
                    interface TaskCompletionCallback {
                        void onCompleted(RuntimeContext rc, String taskId, String subAgentId,
                                String sessionId, String result);
                    }
                }
                """);
        Path client = source.resolve("LegacyCallbacks.java");
        Files.writeString(
                client,
                """
                package compat;
                import io.agentscope.core.agent.RuntimeContext;
                import io.agentscope.harness.agent.subagent.task.TaskRepository.TaskCompletionCallback;
                public class LegacyCallbacks {
                    public static String result;
                    public static TaskCompletionCallback callback() {
                        return (rc, taskId, agentId, sessionId, value) -> result = value;
                    }
                    public static void invoke(TaskCompletionCallback callback, String value) {
                        callback.onCompleted(RuntimeContext.empty(), "task", "worker", "session", value);
                    }
                }
                """);
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "--release",
                                "17",
                                "-classpath",
                                System.getProperty("java.class.path"),
                                "-d",
                                output.toString(),
                                api.toString(),
                                client.toString()));
        try (var loader =
                new URLClassLoader(
                        new URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> legacy = loader.loadClass("compat.LegacyCallbacks");
            var callback =
                    (TaskRepository.TaskCompletionCallback)
                            legacy.getMethod("callback").invoke(null);
            callback.onSettled(
                    RuntimeContext.empty(),
                    "task",
                    "worker",
                    "session",
                    TaskStatus.COMPLETED,
                    "new result",
                    null,
                    null);
            assertEquals("new result", legacy.getField("result").get(null));
            callback.onSettled(
                    RuntimeContext.empty(),
                    "task",
                    "worker",
                    "session",
                    TaskStatus.FAILED,
                    null,
                    "new error",
                    null);
            assertNull(legacy.getField("result").get(null));

            AtomicReference<TaskStatus> status = new AtomicReference<>();
            TaskRepository.TaskSettledCallback settled =
                    (rc, taskId, agentId, sessionId, state, result, error, wake) ->
                            status.set(state);
            var invoke =
                    legacy.getMethod(
                            "invoke", TaskRepository.TaskCompletionCallback.class, String.class);
            invoke.invoke(null, settled, "old result");
            assertEquals(TaskStatus.COMPLETED, status.get());
            invoke.invoke(null, settled, null);
            assertEquals(TaskStatus.FAILED, status.get());
        }
    }

    @Test
    void adoptedFutureDeliversAuthoritativeFailureAndEmptySuccess() throws Exception {
        for (boolean fails : List.of(false, true)) {
            CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
            repo.setCompletionCallback(
                    (TaskRepository.TaskSettledCallback)
                            (rc,
                                    taskId,
                                    subAgentId,
                                    sessionId,
                                    status,
                                    result,
                                    errorMessage,
                                    wake) ->
                                    callback.complete(
                                            new TaskDelivery(
                                                    taskId,
                                                    subAgentId,
                                                    status,
                                                    result,
                                                    errorMessage,
                                                    null)));
            CompletableFuture<String> future = new CompletableFuture<>();
            repo.putTask(
                    RuntimeContext.empty(),
                    "adopted-" + fails,
                    "worker",
                    "session",
                    new TaskRunSpec.AdoptedTaskRunSpec(future));
            if (fails) {
                future.completeExceptionally(new IllegalStateException("adopted error"));
            } else {
                future.complete(null);
            }
            TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
            assertEquals(fails ? TaskStatus.FAILED : TaskStatus.COMPLETED, delivery.status());
            assertNull(delivery.result());
            assertEquals(fails ? "adopted error" : null, delivery.errorMessage());
        }
    }

    @Test
    void cancelledAdoptedTaskNotifiesCancelledNotFailed() throws Exception {
        // Reviewer repro: cancelling an adopted future enters whenComplete's exception branch,
        // but the callback must report the persisted CANCELLED terminal state, never FAILED.
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, subAgentId, sessionId, status, result, errorMessage, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId,
                                                subAgentId,
                                                status,
                                                result,
                                                errorMessage,
                                                null)));
        CompletableFuture<String> future = new CompletableFuture<>();
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "adopted-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.AdoptedTaskRunSpec(future));

        assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "adopted-cancel"));
        assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");

        TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.CANCELLED, delivery.status());
        assertNull(delivery.result());
        assertNull(delivery.errorMessage());
        var record =
                workspaceManager
                        .readTaskRecord(
                                RuntimeContext.empty(), "test-agent", "session", "adopted-cancel")
                        .orElseThrow();
        assertEquals(TaskStatus.CANCELLED, record.getStatus());
    }

    @Test
    void cancelledLocalTaskNotifiesCancelledNotFailed() throws Exception {
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, subAgentId, sessionId, status, result, errorMessage, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId,
                                                subAgentId,
                                                status,
                                                result,
                                                errorMessage,
                                                null)));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "local-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () -> {
                                    started.countDown();
                                    // Cancel interrupts the supplier, which then fails with the
                                    // interrupt flag still set. That failure must not be
                                    // reported as FAILED.
                                    try {
                                        release.await(10, TimeUnit.SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    throw new IllegalStateException("post-cancel failure");
                                }));

        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "local-cancel"));
        release.countDown();
        assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");

        TaskDelivery delivery = callback.get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.CANCELLED, delivery.status());
        assertNull(delivery.result());
        var record =
                workspaceManager
                        .readTaskRecord(
                                RuntimeContext.empty(), "test-agent", "session", "local-cancel")
                        .orElseThrow();
        assertEquals(TaskStatus.CANCELLED, record.getStatus());
    }

    @Test
    @DisplayName("cancelTask stops a local supplier that is already blocked on its subagent run")
    void cancelTaskStopsRunningLocalSupplier() throws Exception {
        CompletableFuture<TaskDelivery> callback = new CompletableFuture<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, subAgentId, sessionId, status, result, errorMessage, wake) ->
                                callback.complete(
                                        new TaskDelivery(
                                                taskId,
                                                subAgentId,
                                                status,
                                                result,
                                                errorMessage,
                                                null)));
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch upstreamCancelled = new CountDownLatch(1);
        // Mirrors AgentSpawnTool's async subagent: the supplier blocks on the subagent's Mono.
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "running-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () ->
                                        Mono.<String>never()
                                                .doOnSubscribe(s -> subscribed.countDown())
                                                .doOnCancel(upstreamCancelled::countDown)
                                                .block()));

        assertTrue(subscribed.await(5, TimeUnit.SECONDS));
        assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "running-cancel"));

        assertTrue(
                upstreamCancelled.await(5, TimeUnit.SECONDS), "running subagent was not cancelled");
        assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");
        assertEquals(TaskStatus.CANCELLED, callback.get(5, TimeUnit.SECONDS).status());
        var record =
                workspaceManager
                        .readTaskRecord(
                                RuntimeContext.empty(), "test-agent", "session", "running-cancel")
                        .orElseThrow();
        assertEquals(TaskStatus.CANCELLED, record.getStatus());
    }

    @Test
    @DisplayName("cancelTask interrupts the worker before a blocking completion listener runs")
    void cancelInterruptsWorkerBeforeCompletionListeners() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch upstreamCancelled = new CountDownLatch(1);
        CountDownLatch releaseListener = new CountDownLatch(1);
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "listener-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () ->
                                        Mono.<String>never()
                                                .doOnSubscribe(s -> subscribed.countDown())
                                                .doOnCancel(upstreamCancelled::countDown)
                                                .block()));
        // Like AgentSpawnTool's lease cleanup, a listener registered on the handle may block.
        task.whenComplete((result, error) -> awaitQuietly(releaseListener));
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));

        Thread canceller =
                new Thread(
                        () ->
                                repo.cancelTask(
                                        RuntimeContext.empty(), "session", "listener-cancel"));
        canceller.start();
        try {
            assertTrue(
                    upstreamCancelled.await(5, TimeUnit.SECONDS),
                    "worker interrupt waited for a completion listener");
        } finally {
            releaseListener.countDown();
            canceller.join(5_000);
        }

        assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");
        assertEquals(TaskStatus.CANCELLED, task.getTaskStatus());
        assertEquals(
                TaskStatus.CANCELLED,
                workspaceManager
                        .readTaskRecord(
                                RuntimeContext.empty(), "test-agent", "session", "listener-cancel")
                        .orElseThrow()
                        .getStatus());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    @DisplayName("cancelTask interrupts a worker whose handle was already cancelled directly")
    void cancelTaskInterruptsWorkerAfterDirectHandleCancel(boolean mayInterruptIfRunning)
            throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch upstreamCancelled = new CountDownLatch(1);
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "handle-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () ->
                                        Mono.<String>never()
                                                .doOnSubscribe(s -> subscribed.countDown())
                                                .doOnCancel(upstreamCancelled::countDown)
                                                .block()));
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));

        // Completing the handle does not stop the supplier, so the worker is still running.
        task.cancel(mayInterruptIfRunning);
        assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "handle-cancel"));

        assertTrue(
                upstreamCancelled.await(5, TimeUnit.SECONDS),
                "worker kept running after cancelTask");
        assertEquals(
                TaskStatus.CANCELLED,
                awaitTerminalRecord(RuntimeContext.empty(), "session", "handle-cancel")
                        .getStatus());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void interruptAfterFailedCancellationWriteIsNotReportedAsFailure(boolean writeThrows)
            throws Exception {
        repo.shutdown();
        AtomicBoolean failNextCancellationWrite = new AtomicBoolean(true);
        workspaceManager =
                new WorkspaceManager(tempDir) {
                    @Override
                    public void writeTaskRecord(
                            RuntimeContext rc,
                            String agentId,
                            String sessionId,
                            TaskRecord record) {
                        if (record.isCancelRequested()
                                && failNextCancellationWrite.compareAndSet(true, false)) {
                            if (writeThrows) {
                                throw new UncheckedIOException(new IOException("disk full"));
                            }
                            return;
                        }
                        super.writeTaskRecord(rc, agentId, sessionId, record);
                    }
                };
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");
        List<TaskDelivery> callbacks = new CopyOnWriteArrayList<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, agentId, sessionId, status, result, error, wake) ->
                                callbacks.add(
                                        new TaskDelivery(
                                                taskId, agentId, status, result, error, null)));
        CountDownLatch subscribed = new CountDownLatch(1);
        BackgroundTask task =
                repo.putTask(
                        RuntimeContext.empty(),
                        "unpersisted-cancel",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () ->
                                        Mono.<String>never()
                                                .doOnSubscribe(s -> subscribed.countDown())
                                                .block()));
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));

        assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "unpersisted-cancel"));
        assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");

        assertEquals(TaskStatus.CANCELLED, task.getTaskStatus());
        TaskRecord record =
                awaitTerminalRecord(RuntimeContext.empty(), "session", "unpersisted-cancel");
        assertEquals(TaskStatus.CANCELLED, record.getStatus());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (callbacks.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(1, callbacks.size(), "callbacks: " + callbacks);
        assertEquals(TaskStatus.CANCELLED, callbacks.get(0).status());
        assertNull(callbacks.get(0).errorMessage());
    }

    @Test
    void cancellationDuringSubmissionFinishesPublishedHandleAsCancelled() throws Exception {
        repo.shutdown();
        CountDownLatch submissionMayReturn = new CountDownLatch(1);
        ThreadPoolExecutor slowSubmitExecutor =
                new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>()) {
                    @Override
                    public void execute(Runnable command) {
                        super.execute(command);
                        // The worker is already running while putTask has not returned yet.
                        awaitQuietly(submissionMayReturn);
                    }
                };
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent", slowSubmitExecutor);
        try {
            CountDownLatch subscribed = new CountDownLatch(1);
            CompletableFuture<BackgroundTask> submitted =
                    CompletableFuture.supplyAsync(
                            () ->
                                    repo.putTask(
                                            RuntimeContext.empty(),
                                            "submit-cancel",
                                            "worker",
                                            "session",
                                            new TaskRunSpec.LocalTaskRunSpec(
                                                    () ->
                                                            Mono.<String>never()
                                                                    .doOnSubscribe(
                                                                            s ->
                                                                                    subscribed
                                                                                            .countDown())
                                                                    .block())));
            assertTrue(subscribed.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(repo.cancelTask(RuntimeContext.empty(), "session", "submit-cancel"));
            } finally {
                submissionMayReturn.countDown();
            }

            BackgroundTask task = submitted.get(5, TimeUnit.SECONDS);
            assertTrue(task.waitForCompletion(5_000), "task did not settle within 5 seconds");
            assertEquals(TaskStatus.CANCELLED, task.getTaskStatus());
            assertEquals(
                    TaskStatus.CANCELLED,
                    repo.getTask(RuntimeContext.empty(), "session", "submit-cancel")
                            .getTaskStatus());
            assertEquals(
                    TaskStatus.CANCELLED,
                    workspaceManager
                            .readTaskRecord(
                                    RuntimeContext.empty(),
                                    "test-agent",
                                    "session",
                                    "submit-cancel")
                            .orElseThrow()
                            .getStatus());
        } finally {
            submissionMayReturn.countDown();
            slowSubmitExecutor.shutdownNow();
        }
    }

    private TaskRecord awaitTerminalRecord(RuntimeContext rc, String sessionId, String taskId)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        TaskRecord record;
        do {
            record =
                    workspaceManager
                            .readTaskRecord(rc, "test-agent", sessionId, taskId)
                            .orElseThrow();
            if (record.getStatus().isTerminal()) return record;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return record;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void unpersistedTerminalStateIsNeverAnnounced(boolean taskFails, boolean writeThrows)
            throws Exception {
        // Storage may fail loudly (writeTaskRecord raises) or silently (WorkspaceManager logs the
        // I/O error and returns normally). The record stays RUNNING either way, so the callback
        // must never report a terminal status; only a completed result is handed over.
        repo.shutdown();
        workspaceManager =
                new WorkspaceManager(tempDir) {
                    @Override
                    public void writeTaskRecord(
                            RuntimeContext rc,
                            String agentId,
                            String sessionId,
                            TaskRecord record) {
                        if (record.getStatus() != null && record.getStatus().isTerminal()) {
                            if (writeThrows) {
                                throw new UncheckedIOException(new IOException("disk full"));
                            }
                            return;
                        }
                        super.writeTaskRecord(rc, agentId, sessionId, record);
                    }
                };
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");
        List<TaskDelivery> callbacks = new CopyOnWriteArrayList<>();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, agentId, sessionId, status, result, error, wake) ->
                                callbacks.add(
                                        new TaskDelivery(
                                                taskId, agentId, status, result, error, null)));
        RuntimeContext rc = RuntimeContext.empty();

        BackgroundTask task =
                repo.putTask(
                        rc,
                        "unpersisted",
                        "worker",
                        "session",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () -> {
                                    if (taskFails) {
                                        throw new IllegalStateException("boom");
                                    }
                                    return "done";
                                }));

        assertTrue(task.waitForCompletion(5_000), "task did not finish within 5 seconds");

        assertEquals(
                TaskStatus.RUNNING,
                workspaceManager
                        .readTaskRecord(rc, "test-agent", "session", "unpersisted")
                        .orElseThrow()
                        .getStatus());
        assertTrue(repo.findPendingDeliveries(rc, "session").isEmpty());
        if (taskFails) {
            assertEquals(List.of(), callbacks);
        } else {
            assertEquals(1, callbacks.size());
            assertEquals(TaskStatus.RUNNING, callbacks.get(0).status());
            assertEquals("done", callbacks.get(0).result());
            assertNull(callbacks.get(0).errorMessage());
        }
    }

    @Test
    void suppressedSettledFailuresRetainDurableErrors() throws Exception {
        AtomicInteger callbacks = new AtomicInteger();
        repo.setCompletionCallback(
                (TaskRepository.TaskSettledCallback)
                        (rc, taskId, agentId, sessionId, status, result, error, wake) ->
                                callbacks.incrementAndGet());
        for (boolean adopted : List.of(false, true)) {
            String sessionId = "suppressed-failure-" + adopted;
            RuntimeContext context =
                    RuntimeContext.builder()
                            .sessionId(sessionId)
                            .put(TaskRepository.SUPPRESS_COMPLETION_CALLBACK, true)
                            .build();
            CompletableFuture<String> future = new CompletableFuture<>();
            TaskRunSpec spec =
                    adopted
                            ? new TaskRunSpec.AdoptedTaskRunSpec(future)
                            : new TaskRunSpec.LocalTaskRunSpec(
                                    () -> {
                                        throw new IllegalStateException(
                                                "suppressed execution error");
                                    });
            BackgroundTask task =
                    repo.putTask(context, "suppressed-task", "worker", sessionId, spec);
            if (adopted) {
                future.completeExceptionally(
                        new IllegalStateException("suppressed execution error"));
            }
            assertTrue(task.waitForCompletion(5000));
            assertEquals(0, callbacks.get());
            List<TaskDelivery> deliveries = repo.findPendingDeliveries(context, sessionId);
            assertEquals(1, deliveries.size());
            TaskDelivery delivery = deliveries.get(0);
            assertEquals("suppressed-task", delivery.taskId());
            assertEquals("worker", delivery.agentId());
            assertEquals(TaskStatus.FAILED, delivery.status());
            assertNull(delivery.result());
            assertEquals("suppressed execution error", delivery.errorMessage());
        }
    }

    // ------------------------------------------------------------------
    //  Cross-node fallback: no local future
    // ------------------------------------------------------------------

    @Test
    @DisplayName("getTask falls back to workspace when localTasks cleared (cross-node simulation)")
    void getTask_fallsBackToWorkspaceAfterLocalTasksCleared() throws Exception {
        String session = "sess-cross";
        String taskId = "task-cross-node";

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-y",
                session,
                new TaskRunSpec.LocalTaskRunSpec(() -> "cross-node result"));

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    return r.isPresent() && r.get().getStatus().isTerminal();
                });

        // Simulate cross-node scenario: fresh JVM overlay, workspace records remain.
        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");

        BackgroundTask synthetic = repo.getTask(RuntimeContext.empty(), session, taskId);
        assertNotNull(synthetic);
        assertEquals(TaskStatus.COMPLETED, synthetic.getTaskStatus());
        assertEquals("cross-node result", synthetic.getResult());
    }

    @Test
    @DisplayName(
            "getTask returns null for unknown task on cross-node node without workspace record")
    void getTask_returnsNullWhenNothingFound() {
        assertNull(repo.getTask(RuntimeContext.empty(), "no-session", "no-task"));
    }

    // ------------------------------------------------------------------
    //  AgentStateStore-scope isolation
    // ------------------------------------------------------------------

    @Test
    @DisplayName("listTasks isolates tasks by sessionId")
    void listTasks_sessionIsolation() throws Exception {
        String sessionA = "sess-a";
        String sessionB = "sess-b";

        repo.putTask(
                RuntimeContext.empty(),
                "task-a1",
                "agent-a",
                sessionA,
                new TaskRunSpec.LocalTaskRunSpec(() -> "result-a"));
        repo.putTask(
                RuntimeContext.empty(),
                "task-b1",
                "agent-b",
                sessionB,
                new TaskRunSpec.LocalTaskRunSpec(() -> "result-b"));

        awaitCondition(
                () -> {
                    BackgroundTask a = repo.getTask(RuntimeContext.empty(), sessionA, "task-a1");
                    BackgroundTask b = repo.getTask(RuntimeContext.empty(), sessionB, "task-b1");
                    return a != null
                            && a.getTaskStatus().isTerminal()
                            && b != null
                            && b.getTaskStatus().isTerminal();
                });

        Collection<BackgroundTask> tasksA = repo.listTasks(RuntimeContext.empty(), sessionA, null);
        Collection<BackgroundTask> tasksB = repo.listTasks(RuntimeContext.empty(), sessionB, null);

        assertEquals(1, tasksA.size());
        assertEquals("task-a1", tasksA.iterator().next().getTaskId());

        assertEquals(1, tasksB.size());
        assertEquals("task-b1", tasksB.iterator().next().getTaskId());
    }

    // ------------------------------------------------------------------
    //  Cancel coordination
    // ------------------------------------------------------------------

    @Test
    @DisplayName("cancelTask writes cancelRequested=true to workspace and marks CANCELLED")
    void cancelTask_writesCancelRequestedToWorkspace() throws Exception {
        String session = "sess-cancel";
        String taskId = "task-cancel";

        // Use latches so task is confirmed RUNNING before we cancel
        CountDownLatch taskRunning = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-slow",
                session,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            taskRunning.countDown();
                            try {
                                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return "slow result";
                        }));

        // Wait until task is confirmed RUNNING so workspace has a RUNNING record
        taskRunning.await(5, java.util.concurrent.TimeUnit.SECONDS);
        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    return r.isPresent() && r.get().getStatus() == TaskStatus.RUNNING;
                });

        boolean cancelled = repo.cancelTask(RuntimeContext.empty(), session, taskId);
        assertTrue(cancelled);

        // Read workspace before releasing the worker: once the latch opens, the async path
        // may persist COMPLETED and would race this assertion under full-suite load.
        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertTrue(record.get().isCancelRequested());
        assertEquals(TaskStatus.CANCELLED, record.get().getStatus());

        release.countDown();
    }

    // ------------------------------------------------------------------
    //  Compaction simulation: task_list from workspace after clear
    // ------------------------------------------------------------------

    @Test
    @DisplayName("listTasks reads from workspace after localTasks cleared (compaction simulation)")
    void listTasks_readsFromWorkspaceAfterCompaction() throws Exception {
        String session = "sess-compact";

        repo.putTask(
                RuntimeContext.empty(),
                "task-c1",
                "agent-z",
                session,
                new TaskRunSpec.LocalTaskRunSpec(() -> "result-c1"));
        repo.putTask(
                RuntimeContext.empty(),
                "task-c2",
                "agent-z",
                session,
                new TaskRunSpec.LocalTaskRunSpec(() -> "result-c2"));

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r1 =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, "task-c1");
                    Optional<TaskRecord> r2 =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, "task-c2");
                    return r1.map(r -> r.getStatus().isTerminal()).orElse(false)
                            && r2.map(r -> r.getStatus().isTerminal()).orElse(false);
                });

        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");

        Collection<BackgroundTask> tasks = repo.listTasks(RuntimeContext.empty(), session, null);
        assertEquals(2, tasks.size());
        assertTrue(tasks.stream().anyMatch(t -> t.getTaskId().equals("task-c1")));
        assertTrue(tasks.stream().anyMatch(t -> t.getTaskId().equals("task-c2")));
    }

    // ------------------------------------------------------------------
    //  Terminal status not overridden
    // ------------------------------------------------------------------

    @Test
    @DisplayName("listTasks does not override COMPLETED workspace status with RUNNING")
    void listTasks_terminalStatusNotOverridden() throws Exception {
        String session = "sess-term";
        String taskId = "task-term";

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-t",
                session,
                new TaskRunSpec.LocalTaskRunSpec(() -> "terminal result"));

        awaitCondition(
                () -> {
                    BackgroundTask t = repo.getTask(RuntimeContext.empty(), session, taskId);
                    return t != null && t.getTaskStatus().isTerminal();
                });

        Collection<BackgroundTask> tasks = repo.listTasks(RuntimeContext.empty(), session, null);
        assertEquals(1, tasks.size());
        assertEquals(TaskStatus.COMPLETED, tasks.iterator().next().getTaskStatus());
    }

    // ------------------------------------------------------------------
    //  Status filter
    // ------------------------------------------------------------------

    @Test
    @DisplayName("listTasks with filter returns only matching status tasks (cross-node)")
    void listTasks_withFilter_crossNode() throws Exception {
        // Use separate sessions to avoid concurrent writes to the same file
        String sessionOk = "sess-filter-ok";
        String sessionErr = "sess-filter-err";

        repo.putTask(
                RuntimeContext.empty(),
                "task-ok",
                "agent-f",
                sessionOk,
                new TaskRunSpec.LocalTaskRunSpec(() -> "ok"));
        repo.putTask(
                RuntimeContext.empty(),
                "task-err",
                "agent-f",
                sessionErr,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            throw new RuntimeException("error");
                        }));

        awaitCondition(
                () -> {
                    Optional<TaskRecord> r1 =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", sessionOk, "task-ok");
                    return r1.map(r -> r.getStatus().isTerminal()).orElse(false);
                });
        awaitCondition(
                () -> {
                    Optional<TaskRecord> r2 =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", sessionErr, "task-err");
                    return r2.map(r -> r.getStatus().isTerminal()).orElse(false);
                });

        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent");

        Collection<BackgroundTask> completed =
                repo.listTasks(RuntimeContext.empty(), sessionOk, TaskStatus.COMPLETED);
        assertEquals(1, completed.size());
        assertEquals("task-ok", completed.iterator().next().getTaskId());

        Collection<BackgroundTask> failed =
                repo.listTasks(RuntimeContext.empty(), sessionErr, TaskStatus.FAILED);
        assertEquals(1, failed.size());
        assertEquals("task-err", failed.iterator().next().getTaskId());
    }

    // ------------------------------------------------------------------
    //  WorkspaceManager task record round-trip
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Task record read stays in the caller's namespace and ignores a root leftover")
    void taskRecordRead_ignoresAnUnnamespacedRootCopy() throws Exception {
        Path ws = tempDir.resolve("namespaced-ws");
        Files.createDirectories(ws);
        NamespaceFactory namespace = rc -> List.of(rc.getUserId());
        LocalFilesystem filesystem = new LocalFilesystem(ws, false, 10, namespace);
        try (WorkspaceManager namespaced = new WorkspaceManager(ws, filesystem, null, namespace)) {
            RuntimeContext alice =
                    RuntimeContext.builder().userId("alice").sessionId("s-1").build();
            RuntimeContext bob = RuntimeContext.builder().userId("bob").sessionId("s-2").build();
            TaskRecord record = new TaskRecord("t1", "agent-a", "parent", "s-1", null);
            record.setStatus(TaskStatus.RUNNING);
            namespaced.writeTaskRecord(alice, "agent-a", "s-1", record);

            Path namespacedFile = ws.resolve("alice/agents/agent-a/tasks/s-1.json");
            assertTrue(
                    Files.isRegularFile(namespacedFile),
                    "the record should land in the caller's namespace");

            // Pre-namespace layout: the same file sitting at the workspace root.
            Path rootCopy = ws.resolve("agents/agent-a/tasks/s-1.json");
            Files.createDirectories(rootCopy.getParent());
            Files.copy(namespacedFile, rootCopy);

            assertTrue(
                    namespaced.readTaskRecord(alice, "agent-a", "s-1", "t1").isPresent(),
                    "the owner still reads its own record");
            assertFalse(
                    namespaced.readTaskRecord(bob, "agent-a", "s-1", "t1").isPresent(),
                    "a root-level leftover must not be served to another identity");
        }
    }

    @Test
    @DisplayName("WorkspaceManager writeTaskRecord / readTaskRecord / listTaskRecords round-trip")
    void workspaceManager_taskRecordRoundTrip() throws Exception {
        TaskRecord r1 = new TaskRecord("t1", "agent-a", "parent", "sess-rt", null);
        r1.setStatus(TaskStatus.RUNNING);
        TaskRecord r2 = new TaskRecord("t2", "agent-b", "parent", "sess-rt", null);
        r2.setStatus(TaskStatus.COMPLETED);
        r2.setResult("my result");

        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "parent", "sess-rt", r1);
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "parent", "sess-rt", r2);

        Optional<TaskRecord> read1 =
                workspaceManager.readTaskRecord(RuntimeContext.empty(), "parent", "sess-rt", "t1");
        assertTrue(read1.isPresent());
        assertEquals(TaskStatus.RUNNING, read1.get().getStatus());

        Optional<TaskRecord> read2 =
                workspaceManager.readTaskRecord(RuntimeContext.empty(), "parent", "sess-rt", "t2");
        assertTrue(read2.isPresent());
        assertEquals("my result", read2.get().getResult());

        Collection<TaskRecord> all =
                workspaceManager.listTaskRecords(RuntimeContext.empty(), "parent", "sess-rt");
        assertEquals(2, all.size());

        Path file = tempDir.resolve("agents/parent/tasks/sess-rt.json");
        assertTrue(Files.exists(file), "Task record JSON file should exist on disk");
    }

    // ------------------------------------------------------------------
    //  Heartbeat: lastUpdatedAt is refreshed for live local tasks
    // ------------------------------------------------------------------

    @Test
    @DisplayName("heartbeat refreshes lastUpdatedAt for a running local task")
    void heartbeat_refreshesLastUpdatedAt() throws Exception {
        String session = "sess-hb";
        String taskId = "task-hb";

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-hb",
                session,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            running.countDown();
                            try {
                                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return "done";
                        }));

        running.await(5, java.util.concurrent.TimeUnit.SECONDS);
        awaitCondition(
                () -> {
                    Optional<TaskRecord> r =
                            workspaceManager.readTaskRecord(
                                    RuntimeContext.empty(), "test-agent", session, taskId);
                    return r.isPresent() && r.get().getStatus() == TaskStatus.RUNNING;
                });

        Instant before =
                workspaceManager
                        .readTaskRecord(RuntimeContext.empty(), "test-agent", session, taskId)
                        .map(TaskRecord::getLastUpdatedAt)
                        .orElseThrow();

        // Small sleep so the clock advances at least 1 ms
        Thread.sleep(10);
        repo.heartbeat();

        Instant after =
                workspaceManager
                        .readTaskRecord(RuntimeContext.empty(), "test-agent", session, taskId)
                        .map(TaskRecord::getLastUpdatedAt)
                        .orElseThrow();

        assertTrue(
                after.isAfter(before),
                "heartbeat() should advance lastUpdatedAt for a live running task");

        release.countDown();
    }

    @Test
    @DisplayName("heartbeat does not touch completed tasks")
    void heartbeat_skipsCompletedTasks() throws Exception {
        String session = "sess-hb-done";
        String taskId = "task-hb-done";

        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-hb-done",
                session,
                new TaskRunSpec.LocalTaskRunSpec(() -> "quick"));

        awaitCondition(
                () ->
                        workspaceManager
                                .readTaskRecord(
                                        RuntimeContext.empty(), "test-agent", session, taskId)
                                .map(r -> r.getStatus().isTerminal())
                                .orElse(false));

        Instant before =
                workspaceManager
                        .readTaskRecord(RuntimeContext.empty(), "test-agent", session, taskId)
                        .map(TaskRecord::getLastUpdatedAt)
                        .orElseThrow();

        Thread.sleep(10);
        repo.heartbeat();

        Instant after =
                workspaceManager
                        .readTaskRecord(RuntimeContext.empty(), "test-agent", session, taskId)
                        .map(TaskRecord::getLastUpdatedAt)
                        .orElseThrow();

        // Completed task's lastUpdatedAt should be unchanged by heartbeat
        assertEquals(before, after, "heartbeat() must not touch already-completed tasks");
    }

    // ------------------------------------------------------------------
    //  Orphan sweeper: stale RUNNING records become FAILED
    // ------------------------------------------------------------------

    @Test
    @DisplayName("sweepOrphanedTasks marks stale RUNNING local task as FAILED")
    void sweepOrphanedTasks_marksStaleRunningAsFailed() throws Exception {
        String session = "sess-sweep";
        String taskId = "task-stale";

        // writeTaskRecord() refreshes lastUpdatedAt, so use that persisted timestamp as the exact
        // zero-timeout sweep boundary.
        TaskRecord stale = new TaskRecord(taskId, "agent-stale", "test-agent", session, null);
        stale.setStatus(TaskStatus.RUNNING);
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", session, stale);

        Instant persistedLastUpdatedAt =
                workspaceManager
                        .readTaskRecord(RuntimeContext.empty(), "test-agent", session, taskId)
                        .map(TaskRecord::getLastUpdatedAt)
                        .orElseThrow();

        // A record on the timeout boundary is stale. recentWindow=1 day scans the just-written
        // session file.
        repo.sweepOrphanedTasks(Duration.ZERO, Duration.ofDays(1), persistedLastUpdatedAt);

        Optional<TaskRecord> swept =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(swept.isPresent());
        assertEquals(
                TaskStatus.FAILED,
                swept.get().getStatus(),
                "Orphaned task should be marked FAILED by sweeper");
        assertTrue(
                swept.get().getErrorMessage() != null
                        && swept.get().getErrorMessage().contains("executor lost"),
                "Error message should indicate executor loss");
    }

    @Test
    @DisplayName("sweepOrphanedTasks does not touch tasks with a live local future")
    void sweepOrphanedTasks_skipsLiveTasks() throws Exception {
        String session = "sess-sweep-live";
        String taskId = "task-live";

        CountDownLatch release = new CountDownLatch(1);
        repo.putTask(
                RuntimeContext.empty(),
                taskId,
                "agent-live",
                session,
                new TaskRunSpec.LocalTaskRunSpec(
                        () -> {
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return "live";
                        }));

        awaitCondition(
                () ->
                        workspaceManager
                                .readTaskRecord(
                                        RuntimeContext.empty(), "test-agent", session, taskId)
                                .map(r -> r.getStatus() == TaskStatus.RUNNING)
                                .orElse(false));

        BackgroundTask live = repo.getTask(RuntimeContext.empty(), session, taskId);
        assertNotNull(live, "Live task handle must exist before sweep");
        assertTrue(!live.isCompleted(), "Task must still be running before sweep");

        // orphanTimeout=ZERO, recentWindow=1 day: everything would qualify, but the live
        // future should still protect this task.
        repo.sweepOrphanedTasks(Duration.ZERO, Duration.ofDays(1));

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(
                TaskStatus.RUNNING,
                record.get().getStatus(),
                "Live task with local future must not be swept");

        release.countDown();
        awaitCondition(() -> live.isCompleted());
    }

    @Test
    @DisplayName("sweepOrphanedTasks does not touch terminal tasks")
    void sweepOrphanedTasks_skipsTerminalTasks() throws Exception {
        String session = "sess-sweep-term";
        String taskId = "task-term-sweep";

        TaskRecord completed = new TaskRecord(taskId, "agent-x", "test-agent", session, null);
        completed.setStatus(TaskStatus.COMPLETED);
        completed.setResult("done");
        completed.setLastUpdatedAt(Instant.now().minusSeconds(7200));
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", session, completed);

        repo.sweepOrphanedTasks(Duration.ZERO, Duration.ofDays(1));

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(
                TaskStatus.COMPLETED, record.get().getStatus(), "Terminal tasks must not be swept");
    }

    @Test
    @DisplayName("sweepOrphanedTasks does not touch remote agent-protocol tasks")
    void sweepOrphanedTasks_skipsRemoteTasks() throws Exception {
        String session = "sess-sweep-remote";
        String taskId = "task-remote-sweep";

        TaskRecord remote = new TaskRecord(taskId, "agent-r", "test-agent", session, null);
        remote.setStatus(TaskStatus.RUNNING);
        remote.setTransportType("agent-protocol");
        remote.setRemoteBaseUrl("http://remote-agent:8080");
        remote.setLastUpdatedAt(Instant.now().minusSeconds(7200));
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", session, remote);

        repo.sweepOrphanedTasks(Duration.ZERO, Duration.ofDays(1));

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(
                TaskStatus.RUNNING,
                record.get().getStatus(),
                "Remote agent-protocol tasks must not be swept (they have their own liveness)");
    }

    @Test
    void taskLookupReattachesToAnAcceptedRemoteTaskAfterRepositoryRestart() throws Exception {
        var context = RuntimeContext.empty();
        String session = "remote-session";
        String taskId = "accepted-task";
        var record = new TaskRecord(taskId, "agent-r", "test-agent", session, null);
        record.setStatus(TaskStatus.RUNNING);
        record.setTransportType("agent-protocol");
        record.setRemoteBaseUrl("http://remote-agent:8080");
        record.setWakeOnCompletion(true);
        workspaceManager.writeTaskRecord(context, "test-agent", session, record);

        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(new WorkspaceManager(tempDir), "test-agent");
        var transport = mock(RemoteSubagentTransport.class);
        when(transport.getStatus(any(), eq(taskId)))
                .thenReturn(new RemoteTaskStatus("success", null));
        when(transport.waitForResult(any(), eq(taskId), eq(120L))).thenReturn("remote result");
        repo.setTransport(transport);
        var delivered = new AtomicReference<String>();
        repo.setCompletionCallback(
                (TaskRepository.WakeupAwareTaskCompletionCallback)
                        (rc, id, child, parent, result, wake) -> {
                            assertEquals(taskId, id);
                            assertEquals(session, parent);
                            assertEquals(Boolean.TRUE, wake);
                            delivered.set(result);
                        });
        verifyNoInteractions(transport);

        assertNotNull(repo.getTask(context, session, taskId));
        awaitCondition(() -> delivered.get() != null);
        assertEquals("remote result", delivered.get());
        assertEquals(
                TaskStatus.COMPLETED,
                workspaceManager
                        .readTaskRecord(context, "test-agent", session, taskId)
                        .orElseThrow()
                        .getStatus());
        verify(transport, never()).submit(any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    //  PeriodicGate throttle for orphan sweep
    // ------------------------------------------------------------------

    @Test
    @DisplayName("sweepOrphanedTasksDefault claims the periodic gate before sweeping")
    void sweepGate_claimsBeforeSweep() throws Exception {
        AtomicInteger claims = new AtomicInteger();
        PeriodicGate countingGate =
                (name, minGap) -> {
                    claims.incrementAndGet();
                    assertTrue(name.startsWith("task-sweep:"));
                    return true;
                };
        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent", countingGate);

        repo.sweepOrphanedTasksDefault_forTest();

        assertEquals(1, claims.get(), "Default sweep path must claim the periodic gate once");
    }

    @Test
    @DisplayName("sweepOrphanedTasksDefault skips sweep when periodic gate denies the claim")
    void sweepGate_deniedClaimSkipsSweep() throws Exception {
        String session = "sess-gate-skip";
        String taskId = "task-gate-skip";

        TaskRecord stale = new TaskRecord(taskId, "a", "test-agent", session, null);
        stale.setStatus(TaskStatus.RUNNING);
        stale.setLastUpdatedAt(Instant.now().minusSeconds(3600));
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", session, stale);

        PeriodicGate denyGate = (name, minGap) -> false;
        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent", denyGate);

        repo.sweepOrphanedTasksDefault_forTest();

        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        RuntimeContext.empty(), "test-agent", session, taskId);
        assertTrue(record.isPresent());
        assertEquals(
                TaskStatus.RUNNING,
                record.get().getStatus(),
                "Stale task should not be swept when the periodic gate denies the claim");
    }

    @Test
    @DisplayName("sweepOrphanedTasksDefault skips a second claim within the min gap")
    void sweepGate_localGateThrottlesSecondSweep() {
        AtomicInteger claims = new AtomicInteger();
        AtomicInteger denials = new AtomicInteger();
        PeriodicGate onceGate =
                (name, minGap) -> {
                    if (claims.get() == 0) {
                        claims.incrementAndGet();
                        return true;
                    }
                    denials.incrementAndGet();
                    return false;
                };
        repo.shutdown();
        repo = WorkspaceTaskRepository.forTests(workspaceManager, "test-agent", onceGate);

        repo.sweepOrphanedTasksDefault_forTest();
        repo.sweepOrphanedTasksDefault_forTest();

        assertEquals(1, claims.get(), "First default sweep must win the gate claim");
        assertEquals(1, denials.get(), "Second default sweep within the gap must be denied");
    }

    // ------------------------------------------------------------------
    //  WorkspaceManager.listAllTaskRecords
    // ------------------------------------------------------------------

    @Test
    @DisplayName("listAllTaskRecords returns records across all sessions for an agent")
    void listAllTaskRecords_returnsAcrossAllSessions() throws Exception {
        TaskRecord r1 = new TaskRecord("task-all-1", "a", "test-agent", "sess-all-1", null);
        r1.setStatus(TaskStatus.COMPLETED);
        TaskRecord r2 = new TaskRecord("task-all-2", "b", "test-agent", "sess-all-2", null);
        r2.setStatus(TaskStatus.FAILED);
        TaskRecord r3 = new TaskRecord("task-all-3", "c", "test-agent", "sess-all-1", null);
        r3.setStatus(TaskStatus.RUNNING);

        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", "sess-all-1", r1);
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", "sess-all-2", r2);
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", "sess-all-1", r3);

        Collection<TaskRecord> all =
                workspaceManager.listAllTaskRecords(
                        RuntimeContext.empty(), "test-agent", Duration.ofDays(1));
        assertEquals(3, all.size(), "Should return all records across all sessions");
        assertTrue(all.stream().anyMatch(r -> "task-all-1".equals(r.getTaskId())));
        assertTrue(all.stream().anyMatch(r -> "task-all-2".equals(r.getTaskId())));
        assertTrue(all.stream().anyMatch(r -> "task-all-3".equals(r.getTaskId())));
    }

    @Test
    @DisplayName("listAllTaskRecords returns empty for unknown agent")
    void listAllTaskRecords_emptyForUnknownAgent() {
        Collection<TaskRecord> all =
                workspaceManager.listAllTaskRecords(
                        RuntimeContext.empty(), "unknown-agent", Duration.ofDays(1));
        assertTrue(all.isEmpty());
    }

    @Test
    @DisplayName("listAllTaskRecords skips files older than recentWindow")
    void listAllTaskRecords_skipsOldFiles() throws Exception {
        // task-new: in a recently-modified file (write it after the old one)
        TaskRecord recent = new TaskRecord("task-new", "a", "test-agent", "sess-recent", null);
        recent.setStatus(TaskStatus.RUNNING);
        workspaceManager.writeTaskRecord(
                RuntimeContext.empty(), "test-agent", "sess-recent", recent);

        // task-old: force its session file's mtime to be 2 days in the past via reflection
        // We write it first so the file exists, then back-date the file.
        TaskRecord old = new TaskRecord("task-old", "b", "test-agent", "sess-old", null);
        old.setStatus(TaskStatus.RUNNING);
        workspaceManager.writeTaskRecord(RuntimeContext.empty(), "test-agent", "sess-old", old);

        Path oldFile = tempDir.resolve("agents/test-agent/tasks/sess-old.json");
        assertTrue(Files.exists(oldFile), "old session file must exist");
        oldFile.toFile().setLastModified(System.currentTimeMillis() - 2 * 86_400_000L);

        // recentWindow = 1 day → the 2-day-old file should be skipped
        Collection<TaskRecord> result =
                workspaceManager.listAllTaskRecords(
                        RuntimeContext.empty(), "test-agent", Duration.ofDays(1));

        assertTrue(
                result.stream().anyMatch(r -> "task-new".equals(r.getTaskId())),
                "Recent task should be included");
        assertTrue(
                result.stream().noneMatch(r -> "task-old".equals(r.getTaskId())),
                "Old task file should be skipped by recentWindow filter");
    }

    // ------------------------------------------------------------------
    //  RemoteFilesystemSpec tasks route
    // ------------------------------------------------------------------

    @Test
    @DisplayName("RemoteFilesystemSpec includes agents/<agentId>/tasks/ as shared route")
    void remoteFilesystemSpec_includesTasksRoute() throws Exception {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystemSpec spec = new RemoteFilesystemSpec(store);

        var fs = spec.toFilesystem(tempDir, "my-agent", rc -> List.of());

        assertTrue(
                fs instanceof CompositeFilesystem,
                "Expected CompositeFilesystem for RemoteFilesystemSpec");

        // Write to the tasks path — should be routed to RemoteFilesystem (InMemoryStore)
        String taskPath = "agents/my-agent/tasks/sess-test.json";
        fs.uploadFiles(
                RuntimeContext.empty(), List.of(Map.entry(taskPath, "{\"test\":true}".getBytes())));

        // Read back via the filesystem — should succeed and return the content
        var readResult = fs.read(RuntimeContext.empty(), taskPath, 0, 0);
        assertTrue(
                readResult.isSuccess(), "Task record read should succeed via CompositeFilesystem");
        assertTrue(
                readResult.fileData().content().contains("test"),
                "Task record content should be readable");
    }

    @Test
    void cancellationListenersObservePersistedTerminalState() throws Exception {
        RuntimeContext context = RuntimeContext.builder().sessionId("cancel-parent").build();
        CountDownLatch release = new CountDownLatch(1);
        BackgroundTask task =
                repo.putTask(
                        context,
                        "cancel-child",
                        "worker",
                        "cancel-parent",
                        new TaskRunSpec.LocalTaskRunSpec(
                                () -> {
                                    try {
                                        release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return "late result";
                                }));
        java.util.concurrent.CompletableFuture<TaskStatus> observed =
                new java.util.concurrent.CompletableFuture<>();
        task.whenComplete(
                (value, error) -> {
                    try {
                        observed.complete(
                                repo.findPendingDeliveries(context, "cancel-parent")
                                        .get(0)
                                        .status());
                    } catch (RuntimeException failure) {
                        observed.completeExceptionally(failure);
                    }
                });
        try {
            repo.cancelTask(context, "cancel-parent", "cancel-child");
            assertEquals(
                    TaskStatus.CANCELLED, observed.get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void executionOwnerCanSuppressWakeupWithoutLosingDurableDelivery() throws Exception {
        AtomicInteger wakeups = new AtomicInteger();
        repo.setCompletionCallback(
                (rc, taskId, agentId, sessionId, result) -> wakeups.incrementAndGet());
        RuntimeContext managed =
                RuntimeContext.builder()
                        .sessionId("managed")
                        .put(TaskRepository.SUPPRESS_COMPLETION_CALLBACK, true)
                        .build();
        var task =
                repo.putTask(
                        managed,
                        "owned",
                        "worker",
                        "managed",
                        new TaskRunSpec.LocalTaskRunSpec(() -> "managed evidence"));
        assertTrue(task.waitForCompletion(5000));
        assertEquals(0, wakeups.get());
        assertEquals(
                "managed evidence", repo.findPendingDeliveries(managed, "managed").get(0).result());
        var chat =
                repo.putTask(
                        RuntimeContext.empty(),
                        "chat",
                        "worker",
                        "chat",
                        new TaskRunSpec.LocalTaskRunSpec(() -> "chat result"));
        assertTrue(chat.waitForCompletion(5000));
        assertEquals(1, wakeups.get());
    }
}
