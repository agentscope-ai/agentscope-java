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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.coordination.LocalPeriodicGate;
import io.agentscope.harness.agent.coordination.PeriodicGate;
import io.agentscope.harness.agent.subagent.protocol.RemotePendingConfirm;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Workspace-backed {@link TaskRepository} that uses {@link WorkspaceManager} as the authoritative
 * truth source for task state, while maintaining in-memory {@link BackgroundTask} handles as a
 * local performance overlay for tasks running on the current node.
 *
 * <p>Storage layout: {@code agents/<parentAgentId>/tasks/<sessionId>.json} — a JSON map of
 * {@code taskId → TaskRecord}, consistent with how sessions are stored. In distributed deployments
 * using {@code RemoteFilesystemSpec}, this path is automatically routed to shared storage, making
 * task state visible to any node. In sandbox mode the injected filesystem is a per-call proxy with
 * no live sandbox between calls, so task records are persisted on the host workspace instead of
 * inside the sandbox — see the task-record routing in {@code WorkspaceManager}.
 *
 * <p>The in-memory {@code localTasks} map is keyed by workspace namespace, session ID and task ID
 * so local handles follow the same isolation scope as persisted task records.
 *
 * <p>Distributed semantics:
 *
 * <ul>
 *   <li>Task execution is sticky to the originating node (the node that called {@link #putTask}).
 *   <li>Any node can read task status via {@link #getTask} or {@link #listTasks} by falling back
 *       to workspace records when no local future exists.
 *   <li>{@code block=true} on a non-originating node degrades gracefully to reading the latest
 *       persisted terminal state without hanging.
 *   <li>Cancellation sets a {@link TaskRecord#isCancelRequested()} flag in workspace storage;
 *       the originating node checks this flag before invoking the subagent for best-effort cancel.
 *   <li>Remote {@link TaskRunSpec.RemoteTaskRunSpec} tasks use a {@link RemoteSubagentTransport}
 *       (Agent Protocol by default) and persist {@link TaskRecord#getRemoteBaseUrl()} for
 *       cross-node resume.
 *   <li>Orphan sweeping is throttled via {@link PeriodicGate}: use {@link
 *       io.agentscope.harness.agent.coordination.StoreBackedPeriodicGate} for cross-replica
 *       deduplication, or {@link LocalPeriodicGate} (the default) for single-process deployments.
 *       Prefer a control-plane hosted {@link TaskRepository} when available — that path runs a
 *       leader-only sweep and does not use this workspace repository at all.
 * </ul>
 */
public class WorkspaceTaskRepository implements TaskRepository {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceTaskRepository.class);

    private static final String TRANSPORT_AGENT_PROTOCOL = AgentProtocolTransport.TYPE;

    /** Short, fixed poll interval used while a remote task is awaiting user confirmation. */
    private static final long AWAITING_CONFIRM_POLL_MS = 750L;

    private volatile long awaitingConfirmPollMs = AWAITING_CONFIRM_POLL_MS;

    /**
     * How often (in seconds) the heartbeat refreshes {@code lastUpdatedAt} for live local tasks.
     * Must be well below {@link #ORPHAN_TIMEOUT_MINUTES} to avoid false orphan detection.
     */
    static final int HEARTBEAT_INTERVAL_SECONDS = 30;

    /**
     * How long (in minutes) a non-terminal local task may remain un-heartbeated before the sweeper
     * marks it {@link TaskStatus#FAILED}. Should be several multiples of
     * {@link #HEARTBEAT_INTERVAL_SECONDS} to tolerate transient delays.
     */
    static final int ORPHAN_TIMEOUT_MINUTES = 10;

    /** How often (in minutes) the orphan sweeper scans all workspace task records. */
    static final int SWEEP_INTERVAL_MINUTES = 5;

    private final WorkspaceManager workspaceManager;
    private final String parentAgentId;
    private final PeriodicGate periodicGate;
    private volatile RemoteSubagentTransport transport;

    /**
     * In-memory local task handles, isolated by workspace namespace and parent session.
     */
    private final Map<LocalTaskKey, BackgroundTask> localTasks = new ConcurrentHashMap<>();

    /**
     * Maps {@code localKey} → {@code sessionId} for heartbeat updates of running tasks.
     */
    private final Map<LocalTaskKey, String> localTaskSessionIds = new ConcurrentHashMap<>();

    /**
     * Maps {@code localKey} → {@link RuntimeContext} captured at {@code putTask} time so the
     * background future and the heartbeat thread can persist task state under the originating
     * user's namespace.
     */
    private final Map<LocalTaskKey, RuntimeContext> localTaskContexts = new ConcurrentHashMap<>();

    /**
     * Cancellation state of local tasks whose supplier has not exited, so {@link #cancelTask} can
     * interrupt a subagent run that is still in progress, even after its handle completed.
     */
    private final Map<LocalTaskKey, LocalRun> localRuns = new ConcurrentHashMap<>();

    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final ScheduledExecutorService maintenanceScheduler;

    private volatile TaskCompletionCallback completionCallback;

    public WorkspaceTaskRepository(WorkspaceManager workspaceManager, String parentAgentId) {
        this(workspaceManager, parentAgentId, new LocalPeriodicGate());
    }

    /**
     * Creates a repository with an explicit {@link PeriodicGate} for orphan-sweep throttling.
     *
     * <p>Pass a {@link io.agentscope.harness.agent.coordination.StoreBackedPeriodicGate} when a
     * shared {@code BaseStore} is available so only one replica sweeps per interval.
     */
    public WorkspaceTaskRepository(
            WorkspaceManager workspaceManager, String parentAgentId, PeriodicGate periodicGate) {
        this(
                workspaceManager,
                parentAgentId,
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r);
                            t.setDaemon(true);
                            t.setName("ws-task-" + t.getId());
                            return t;
                        }),
                true,
                true,
                periodicGate);
    }

    public WorkspaceTaskRepository(
            WorkspaceManager workspaceManager, String parentAgentId, ExecutorService executor) {
        this(workspaceManager, parentAgentId, executor, false, true, new LocalPeriodicGate());
    }

    /**
     * Test-only factory without background heartbeat or orphan sweeper threads.
     *
     * <p>Unit tests invoke {@link #heartbeat()} and {@link #sweepOrphanedTasks} directly; leaving
     * the maintenance scheduler enabled causes flaky races on slow CI hosts (notably Windows).
     */
    public static WorkspaceTaskRepository forTests(
            WorkspaceManager workspaceManager, String parentAgentId) {
        ExecutorService testExecutor =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "ws-task-test");
                            t.setDaemon(true);
                            return t;
                        });
        // Test helper creates its own executor, so repository must own and shut it down.
        return new WorkspaceTaskRepository(
                workspaceManager,
                parentAgentId,
                testExecutor,
                true,
                false,
                new LocalPeriodicGate());
    }

    /**
     * Test-only factory with a caller-supplied {@link PeriodicGate} and no maintenance threads.
     */
    public static WorkspaceTaskRepository forTests(
            WorkspaceManager workspaceManager, String parentAgentId, PeriodicGate periodicGate) {
        ExecutorService testExecutor =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "ws-task-test");
                            t.setDaemon(true);
                            return t;
                        });
        return new WorkspaceTaskRepository(
                workspaceManager, parentAgentId, testExecutor, true, false, periodicGate);
    }

    /** Test-only factory with a caller-supplied executor and no maintenance threads. */
    public static WorkspaceTaskRepository forTests(
            WorkspaceManager workspaceManager, String parentAgentId, ExecutorService executor) {
        return new WorkspaceTaskRepository(
                workspaceManager, parentAgentId, executor, false, false, new LocalPeriodicGate());
    }

    private WorkspaceTaskRepository(
            WorkspaceManager workspaceManager,
            String parentAgentId,
            ExecutorService executor,
            boolean ownsExecutor,
            boolean enableMaintenance,
            PeriodicGate periodicGate) {
        this.workspaceManager = workspaceManager;
        this.parentAgentId = parentAgentId != null ? parentAgentId : "HarnessAgent";
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
        this.periodicGate = periodicGate != null ? periodicGate : new LocalPeriodicGate();
        this.transport = new AgentProtocolTransport();
        if (enableMaintenance) {
            ScheduledExecutorService scheduler =
                    Executors.newSingleThreadScheduledExecutor(
                            r -> {
                                Thread t = new Thread(r);
                                t.setDaemon(true);
                                t.setName("ws-task-maint-" + t.getId());
                                return t;
                            });
            scheduler.scheduleAtFixedRate(
                    this::heartbeat,
                    HEARTBEAT_INTERVAL_SECONDS,
                    HEARTBEAT_INTERVAL_SECONDS,
                    TimeUnit.SECONDS);
            // Jitter the first sweep in [0, SWEEP_INTERVAL_MINUTES) to spread load when multiple
            // nodes start simultaneously.
            long sweepJitterSeconds =
                    ThreadLocalRandom.current().nextLong(SWEEP_INTERVAL_MINUTES * 60L);
            scheduler.scheduleAtFixedRate(
                    this::sweepOrphanedTasksDefault,
                    sweepJitterSeconds,
                    SWEEP_INTERVAL_MINUTES * 60L,
                    TimeUnit.SECONDS);
            this.maintenanceScheduler = scheduler;
        } else {
            this.maintenanceScheduler = null;
        }
    }

    @Override
    public void setCompletionCallback(TaskCompletionCallback callback) {
        this.completionCallback = callback;
    }

    /**
     * Test-only hook to inject a fake {@link RemoteSubagentTransport}, bypassing real HTTP calls
     * for remote task tests.
     */
    void setTransport(RemoteSubagentTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    /**
     * Test-only hook to shrink the awaiting-confirm poll interval so tests exercising several
     * confirming polls do not pay the production 750ms granularity. Call before {@link #putTask}
     * starts the polling loop.
     */
    void setAwaitingConfirmPollMs(long pollMs) {
        this.awaitingConfirmPollMs = Math.max(1L, pollMs);
    }

    @Override
    public BackgroundTask putTask(
            RuntimeContext rc,
            String taskId,
            String subAgentId,
            String sessionId,
            TaskRunSpec spec) {
        RuntimeContext capturedRc = rc != null ? rc : RuntimeContext.empty();
        TaskRecord record = new TaskRecord(taskId, subAgentId, parentAgentId, sessionId, null);
        record.setStatus(TaskStatus.PENDING);
        record.setWakeOnCompletion(spec.wakeOnCompletion());
        if (spec instanceof TaskRunSpec.RemoteTaskRunSpec remote) {
            if (Boolean.TRUE.equals(capturedRc.get(SUPPRESS_COMPLETION_CALLBACK))) {
                record.setCompletionCallbackSuppressed(true);
            }
            record.setTransportType(TRANSPORT_AGENT_PROTOCOL);
            record.setRemoteBaseUrl(remote.baseUrl());
            record.setRemoteHeaders(
                    remote.headers() == null
                            ? null
                            : Collections.unmodifiableMap(remote.headers()));
        }
        persistRecord(capturedRc, sessionId, record);

        LocalTaskKey localKey = localKey(capturedRc, sessionId, taskId);
        CompletableFuture<String> future;

        if (spec instanceof TaskRunSpec.AdoptedTaskRunSpec adopted) {
            // The future is already running (promoted from a timed-out sync execution).
            // Skip executor submission; just wire up status-tracking callbacks.
            future = adopted.future();
            updateStatus(capturedRc, sessionId, taskId, TaskStatus.RUNNING, null, null);
            final String sid = sessionId;
            future.whenComplete(
                    (result, err) -> {
                        if (adopted.future().isCancelled()) {
                            settleAndNotify(
                                    capturedRc,
                                    sid,
                                    taskId,
                                    subAgentId,
                                    TaskStatus.CANCELLED,
                                    null,
                                    null,
                                    adopted.wakeOnCompletion());
                        } else if (err != null) {
                            settleAndNotify(
                                    capturedRc,
                                    sid,
                                    taskId,
                                    subAgentId,
                                    TaskStatus.FAILED,
                                    null,
                                    failureMessage(err),
                                    adopted.wakeOnCompletion());
                        } else {
                            settleAndNotify(
                                    capturedRc,
                                    sid,
                                    taskId,
                                    subAgentId,
                                    TaskStatus.COMPLETED,
                                    result,
                                    null,
                                    adopted.wakeOnCompletion());
                        }
                    });
        } else if (spec instanceof TaskRunSpec.LocalTaskRunSpec local) {
            return startLocalTask(capturedRc, localKey, sessionId, taskId, subAgentId, local);
        } else if (spec instanceof TaskRunSpec.RemoteTaskRunSpec remote) {
            future =
                    CompletableFuture.supplyAsync(
                            () ->
                                    runRemoteTask(
                                            capturedRc,
                                            sessionId,
                                            taskId,
                                            subAgentId,
                                            remote,
                                            true),
                            executor);
        } else {
            throw new IllegalArgumentException("Unsupported TaskRunSpec: " + spec.getClass());
        }

        BackgroundTask bgTask = new BackgroundTask(taskId, subAgentId, future);
        publishLocalTask(capturedRc, localKey, sessionId, bgTask);
        return bgTask;
    }

    /**
     * Publishes the handle and its cancellation state before the supplier is submitted, so a
     * concurrent {@link #cancelTask} always finds them once the supplier can run.
     */
    private BackgroundTask startLocalTask(
            RuntimeContext rc,
            LocalTaskKey key,
            String sessionId,
            String taskId,
            String subAgentId,
            TaskRunSpec.LocalTaskRunSpec local) {
        CompletableFuture<String> future = new CompletableFuture<>();
        LocalRun run = new LocalRun();
        BackgroundTask bgTask = new BackgroundTask(taskId, subAgentId, future);
        localRuns.put(key, run);
        // Completing the handle directly does not stop a running supplier, so only a run no worker
        // has claimed is dropped here; a started worker unregisters itself when it exits.
        future.whenComplete(
                (result, error) -> {
                    if (run.closeIfUnstarted()) localRuns.remove(key, run);
                });
        publishLocalTask(rc, key, sessionId, bgTask);
        try {
            future.completeAsync(
                    () -> {
                        try {
                            return runLocalSupplier(
                                    rc, sessionId, taskId, subAgentId, local, run, future);
                        } finally {
                            localRuns.remove(key, run);
                        }
                    },
                    executor);
        } catch (RuntimeException e) {
            localRuns.remove(key, run);
            localTasks.remove(key, bgTask);
            localTaskSessionIds.remove(key);
            localTaskContexts.remove(key);
            throw e;
        }
        return bgTask;
    }

    private void publishLocalTask(
            RuntimeContext rc, LocalTaskKey key, String sessionId, BackgroundTask bgTask) {
        localTasks.put(key, bgTask);
        localTaskSessionIds.put(key, sessionId != null ? sessionId : "");
        localTaskContexts.put(key, rc);
    }

    // Match the failure exposed by BackgroundTask.getError() so live reads, delivery,
    // and reads after repository restoration preserve the same primary error text.
    private static String failureMessage(Throwable failure) {
        Throwable exposed =
                failure instanceof CompletionException ? failure : new CompletionException(failure);
        if (exposed.getCause() instanceof Exception cause) exposed = cause;
        return exposed.getMessage() != null
                ? exposed.getMessage()
                : exposed.getClass().getSimpleName();
    }

    private String runLocalSupplier(
            RuntimeContext rc,
            String sessionId,
            String taskId,
            String subAgentId,
            TaskRunSpec.LocalTaskRunSpec local,
            LocalRun run,
            CompletableFuture<String> future) {
        // Write RUNNING before the worker becomes interruptible, so cancellation cannot interrupt
        // this workspace write. A cancel landing in between is seen by run.start().
        if (!startLocalRun(rc, sessionId, taskId) || !run.start(Thread.currentThread())) {
            markCancelled(rc, sessionId, taskId);
            future.cancel(false);
            return null;
        }
        try {
            String result;
            try {
                result = local.execution().get();
            } finally {
                // Clear an interrupt from cancelTask before touching the workspace again and
                // before the executor reuses the thread.
                run.finish();
            }
            if (isLocalCancellation(rc, sessionId, taskId, run)) {
                markCancelled(rc, sessionId, taskId);
                future.cancel(false);
                return null;
            }
            settleAndNotify(
                    rc,
                    sessionId,
                    taskId,
                    subAgentId,
                    TaskStatus.COMPLETED,
                    result,
                    null,
                    local.wakeOnCompletion());
            return result;
        } catch (Exception e) {
            if (isLocalCancellation(rc, sessionId, taskId, run)) {
                // The failure is the interrupt cancelTask sent, even when its write was lost.
                settleAndNotify(
                        rc,
                        sessionId,
                        taskId,
                        subAgentId,
                        TaskStatus.CANCELLED,
                        null,
                        null,
                        local.wakeOnCompletion());
                future.cancel(false);
                return null;
            }
            RuntimeException failure =
                    e instanceof RuntimeException re ? re : new RuntimeException(e);
            settleAndNotify(
                    rc,
                    sessionId,
                    taskId,
                    subAgentId,
                    TaskStatus.FAILED,
                    null,
                    failureMessage(failure),
                    local.wakeOnCompletion());
            throw failure;
        }
    }

    // In-memory intent covers a cancellation whose workspace write failed; the record covers a
    // cancellation requested through another repository instance.
    private boolean isLocalCancellation(
            RuntimeContext rc, String sessionId, String taskId, LocalRun run) {
        if (run.isCancelled()) {
            return true;
        }
        Optional<TaskRecord> latest =
                workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
        return latest.isPresent() && latest.get().isCancelRequested();
    }

    private String runRemoteTask(
            RuntimeContext rc,
            String sessionId,
            String taskId,
            String subAgentId,
            TaskRunSpec.RemoteTaskRunSpec remote,
            boolean submitRemote) {
        RemoteTarget target = new RemoteTarget(remote.baseUrl(), remote.headers());
        try {
            Optional<TaskRecord> latest =
                    workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
            if (latest.isPresent() && latest.get().isCancelRequested()) {
                markCancelled(rc, sessionId, taskId);
                return null;
            }
            if (submitRemote) {
                RemoteSubmitContext context =
                        remote.context() != null ? remote.context() : RemoteSubmitContext.empty();
                transport.submit(target, taskId, subAgentId, remote.input(), context);
                updateStatus(rc, sessionId, taskId, TaskStatus.RUNNING, null, null);
            }
            String result = pollRemoteUntilDone(rc, sessionId, taskId, target);
            if (result != null) {
                settleAndNotify(
                        rc,
                        sessionId,
                        taskId,
                        subAgentId,
                        TaskStatus.COMPLETED,
                        result,
                        null,
                        remote.wakeOnCompletion());
            }
            return result;
        } catch (Exception e) {
            RuntimeException failure =
                    e instanceof RuntimeException re ? re : new RuntimeException(e);
            settleAndNotify(
                    rc,
                    sessionId,
                    taskId,
                    subAgentId,
                    TaskStatus.FAILED,
                    null,
                    failureMessage(failure),
                    remote.wakeOnCompletion());
            throw failure;
        }
    }

    private String pollRemoteUntilDone(
            RuntimeContext rc, String sessionId, String taskId, RemoteTarget target)
            throws Exception {
        int attempt = 0;
        boolean wasAwaitingConfirm = false;
        while (!Thread.currentThread().isInterrupted()) {
            Optional<TaskRecord> wr =
                    workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
            if (wr.isPresent() && wr.get().isCancelRequested()) {
                try {
                    transport.cancel(target, taskId);
                } catch (Exception ex) {
                    log.debug("Remote cancel after local cancel flag: {}", ex.getMessage());
                }
                markCancelled(rc, sessionId, taskId);
                return null;
            }
            RemoteTaskStatus st = transport.getStatus(target, taskId);
            if (st.isAwaitingConfirm()) {
                wasAwaitingConfirm = true;
                updateAwaitingConfirm(rc, sessionId, taskId, true, st.pendingConfirms());
                Thread.sleep(awaitingConfirmPollMs);
                continue;
            }
            if (wasAwaitingConfirm) {
                updateAwaitingConfirm(rc, sessionId, taskId, false, null);
                wasAwaitingConfirm = false;
            }
            if (st.isTerminalSuccess()) {
                String result = transport.waitForResult(target, taskId, 120);
                updateStatus(rc, sessionId, taskId, TaskStatus.COMPLETED, result, null);
                return result;
            }
            if (st.isTerminalFailure()) {
                String err = st.error() != null ? st.error() : "remote task error";
                updateStatus(rc, sessionId, taskId, TaskStatus.FAILED, null, err);
                throw new RuntimeException(err);
            }
            if (st.isCancelled()) {
                markCancelled(rc, sessionId, taskId);
                return null;
            }
            // pending, running, empty: keep polling with exponential backoff
            long sleepMs = Math.min(5_000L, 200L * (1L << Math.min(attempt++, 4)));
            Thread.sleep(sleepMs);
        }
        Thread.currentThread().interrupt();
        markCancelled(rc, sessionId, taskId);
        return null;
    }

    /**
     * Persists {@link TaskRecord#isAwaitingConfirm()} and {@link TaskRecord#getPendingConfirms()}
     * without touching {@link TaskRecord#getStatus()} — the task remains {@code RUNNING} while
     * paused for user confirmation. No-op once the record has reached a terminal state, and no-op
     * when the awaiting flag and pending list are unchanged (avoids rewriting workspace JSON on
     * every poll while blocked on confirmation).
     */
    private void updateAwaitingConfirm(
            RuntimeContext rc,
            String sessionId,
            String taskId,
            boolean awaiting,
            List<RemotePendingConfirm> pendingConfirms) {
        Optional<TaskRecord> existing =
                workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
        if (existing.isEmpty()) {
            return;
        }
        TaskRecord record = existing.get();
        if (record.getStatus() != null && record.getStatus().isTerminal()) {
            return;
        }
        List<RemotePendingConfirm> nextPending = awaiting ? pendingConfirms : null;
        if (record.isAwaitingConfirm() == awaiting
                && pendingConfirmsUnchanged(record.getPendingConfirms(), nextPending)) {
            return;
        }
        record.setAwaitingConfirm(awaiting);
        record.setPendingConfirms(nextPending);
        persistRecord(rc, sessionId, record);
    }

    private static boolean pendingConfirmsUnchanged(
            List<RemotePendingConfirm> current, List<RemotePendingConfirm> next) {
        if (current == null || current.isEmpty()) {
            return next == null || next.isEmpty();
        }
        if (next == null || next.isEmpty()) {
            return false;
        }
        return current.equals(next);
    }

    @Override
    public BackgroundTask getTask(RuntimeContext rc, String sessionId, String taskId) {
        BackgroundTask local = localTasks.get(localKey(rc, sessionId, taskId));
        if (local != null) {
            return local;
        }
        // Fall back to workspace record — construct a synthetic completed/failed BackgroundTask
        Optional<TaskRecord> record =
                workspaceManager.readTaskRecord(
                        rc != null ? rc : RuntimeContext.empty(), parentAgentId, sessionId, taskId);
        return record.map(r -> syntheticTask(rc != null ? rc : RuntimeContext.empty(), r))
                .orElse(null);
    }

    @Override
    public Collection<BackgroundTask> listTasks(
            RuntimeContext rc, String sessionId, TaskStatus filter) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        Collection<TaskRecord> records =
                workspaceManager.listTaskRecords(effRc, parentAgentId, sessionId);

        List<BackgroundTask> result = new ArrayList<>();
        for (TaskRecord wsRecord : records) {
            BackgroundTask effective = effectiveTask(effRc, sessionId, wsRecord);
            if (filter == null || effective.getTaskStatus() == filter) {
                result.add(effective);
            }
        }
        return result;
    }

    /**
     * Builds the summary view from a single {@code listTaskRecords} read. Delivery status comes
     * from the same snapshot, so the number of whole-file reads does not grow with the task count
     * (#4459). Nothing is cached between calls, so a subsequent summary sees newly delivered
     * tasks.
     */
    @Override
    public List<TaskSummaryEntry> listTaskSummary(RuntimeContext rc, String sessionId) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        Collection<TaskRecord> records =
                workspaceManager.listTaskRecords(effRc, parentAgentId, sessionId);
        List<TaskSummaryEntry> entries = new ArrayList<>(records.size());
        for (TaskRecord wsRecord : records) {
            entries.add(
                    new TaskSummaryEntry(
                            effectiveTask(effRc, sessionId, wsRecord), wsRecord.isDelivered()));
        }
        return entries;
    }

    /**
     * Resolves the task to expose for a persisted record: the live local handle while the record
     * is non-terminal, otherwise a synthetic handle backed by the stored state. Never override a
     * terminal workspace status with a local RUNNING state from an old handle.
     */
    private BackgroundTask effectiveTask(
            RuntimeContext effRc, String sessionId, TaskRecord wsRecord) {
        LocalTaskKey key = localKey(effRc, sessionId, wsRecord.getTaskId());
        BackgroundTask local = localTasks.get(key);
        if (local != null && !wsRecord.getStatus().isTerminal()) {
            return local;
        }
        return syntheticTask(effRc, wsRecord);
    }

    @Override
    public boolean cancelTask(RuntimeContext rc, String sessionId, String taskId) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        boolean found = false;

        BackgroundTask local = localTasks.get(localKey(effRc, sessionId, taskId));
        if (local != null) {
            found = true;
        }

        // Always write cancelRequested flag to workspace for cross-node coordination
        Optional<TaskRecord> existing = persistCancellation(effRc, sessionId, taskId);
        if (existing.isPresent()) {
            TaskRecord snapshot = existing.get();
            boolean agentProtocol =
                    snapshot.isAgentProtocolTransport() && snapshot.getRemoteBaseUrl() != null;

            // Completion listeners must observe durable cancellation, never a still-running record.
            // Interrupt first: completing the handle runs listeners on this thread, which may
            // block.
            interruptLocalRun(localKey(effRc, sessionId, taskId));
            if (local != null) local.cancel(true);

            if (agentProtocol) {
                try {
                    transport.cancel(
                            new RemoteTarget(
                                    snapshot.getRemoteBaseUrl(), snapshot.getRemoteHeaders()),
                            taskId);
                } catch (Exception e) {
                    log.warn("Remote cancel failed for task {}: {}", taskId, e.getMessage());
                }
            }
            return true;
        }

        interruptLocalRun(localKey(effRc, sessionId, taskId));
        if (local != null) local.cancel(true);
        return found;
    }

    // ---- Phase B-3 push delivery -----------------------------------------------------------

    @Override
    public List<TaskDelivery> findPendingDeliveries(RuntimeContext rc, String sessionId) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        Collection<TaskRecord> records =
                workspaceManager.listTaskRecords(effRc, parentAgentId, sessionId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<TaskRecord> ordered = new ArrayList<>(records);
        ordered.sort(
                Comparator.comparing(
                        TaskRecord::getLastUpdatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        List<TaskDelivery> out = new ArrayList<>();
        for (TaskRecord r : ordered) {
            if (r.getStatus() == null || !r.getStatus().isTerminal()) continue;
            if (r.isDelivered()) continue;
            out.add(
                    new TaskDelivery(
                            r.getTaskId(),
                            r.getSubAgentId(),
                            r.getStatus(),
                            r.getResult(),
                            r.getErrorMessage(),
                            r.getLastUpdatedAt()));
        }
        return out;
    }

    /**
     * Stamps {@code deliveredAt} on the persisted record. Idempotent — the first non-null write
     * wins; subsequent calls bail out without touching workspace storage. Uses an independent
     * read-modify-write path rather than going through {@link #updateStatus} so the heartbeat /
     * orphan-sweeper cannot accidentally clobber the field via their RUNNING/FAILED writes
     * (those paths reconstruct the record around status-only fields).
     */
    @Override
    public void markDelivered(RuntimeContext rc, String sessionId, String taskId) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        Optional<TaskRecord> existing =
                workspaceManager.readTaskRecord(effRc, parentAgentId, sessionId, taskId);
        if (existing.isEmpty()) return;
        TaskRecord r = existing.get();
        if (r.getDeliveredAt() != null) return; // already delivered
        r.setDeliveredAt(Instant.now());
        persistRecord(effRc, sessionId, r);
    }

    @Override
    public boolean isDelivered(RuntimeContext rc, String sessionId, String taskId) {
        RuntimeContext effRc = rc != null ? rc : RuntimeContext.empty();
        return workspaceManager
                .readTaskRecord(effRc, parentAgentId, sessionId, taskId)
                .map(TaskRecord::isDelivered)
                .orElse(false);
    }

    @Override
    public void shutdown() {
        if (maintenanceScheduler != null) {
            maintenanceScheduler.shutdown();
            try {
                if (!maintenanceScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    maintenanceScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                maintenanceScheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (ownsExecutor && executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(60, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Refreshes {@code lastUpdatedAt} in the workspace for every live local task that is still
     * running. Called on a fixed schedule so the orphan sweeper can distinguish a genuinely
     * running task from one whose originating node has disappeared.
     *
     * <p>Package-private for direct invocation in unit tests.
     */
    void heartbeat() {
        localTasks.forEach(
                (key, task) -> {
                    if (!task.isCompleted()) {
                        String sid = localTaskSessionIds.get(key);
                        if (sid == null) {
                            return;
                        }
                        RuntimeContext rc = localTaskContexts.get(key);
                        if (rc == null) {
                            rc = RuntimeContext.empty();
                        }
                        try {
                            updateStatus(rc, sid, task.getTaskId(), TaskStatus.RUNNING, null, null);
                        } catch (Exception e) {
                            log.debug(
                                    "Heartbeat update failed for task {}: {}",
                                    task.getTaskId(),
                                    e.getMessage());
                        }
                    }
                });
    }

    /** Package-private entry point for unit tests that need to invoke the default sweep path. */
    void sweepOrphanedTasksDefault_forTest() {
        sweepOrphanedTasksDefault();
    }

    private void sweepOrphanedTasksDefault() {
        Duration sweepInterval = Duration.ofSeconds(SWEEP_INTERVAL_MINUTES * 60L);
        // Throttle via PeriodicGate: LocalPeriodicGate for single-process, StoreBacked for
        // cross-replica deduplication. Sweep itself is idempotent, so a lost claim is harmless.
        if (!periodicGate.tryClaim("task-sweep:" + parentAgentId, sweepInterval)) {
            log.debug("Skipping orphan sweep for {} — periodic gate denied claim", parentAgentId);
            return;
        }

        // recentWindow = 2× orphan timeout + 1 sweep cycle.
        // The 2× factor ensures we never miss a task right at the orphan threshold
        // (the file could have been written exactly orphanTimeout ago).
        // The +1 cycle buffer handles clock skew and sweep scheduling jitter.
        Duration orphanTimeout = Duration.ofMinutes(ORPHAN_TIMEOUT_MINUTES);
        Duration recentWindow = orphanTimeout.multipliedBy(2).plus(sweepInterval);
        sweepOrphanedTasks(orphanTimeout, recentWindow);
    }

    /**
     * Scans all persisted task records for this agent and marks non-terminal, non-remote tasks as
     * {@link TaskStatus#FAILED} when their {@code lastUpdatedAt} is older than
     * {@code orphanTimeout}.
     *
     * <p>A task is considered <em>orphaned</em> when the node that originated it has failed before
     * writing a terminal status and the {@link #heartbeat()} has therefore stopped. Remote
     * ({@code agent-protocol}) tasks are excluded because their liveness is governed by the remote
     * endpoint, not by this node's heartbeat.
     *
     * <p>Remote stores with CAS support recheck persisted liveness on conflicts, so a heartbeat
     * racing the scan is not overwritten by an outdated orphan decision.
     *
     * <p>Package-private for direct invocation in unit tests.
     *
     * @param orphanTimeout how long a non-terminal local task may remain un-heartbeated before it
     *     is considered orphaned
     * @param recentWindow retained for compatibility; maintenance includes old files because
     *     downtime may exceed the recent-file window
     */
    void sweepOrphanedTasks(Duration orphanTimeout, Duration recentWindow) {
        sweepOrphanedTasks(orphanTimeout, recentWindow, Instant.now());
    }

    /**
     * Sweeps orphaned tasks using the supplied sweep time.
     *
     * <p>Package-private so tests can verify the timeout boundary without depending on the
     * platform clock resolution.
     */
    void sweepOrphanedTasks(Duration orphanTimeout, Duration recentWindow, Instant sweepTime) {
        try {
            Collection<WorkspaceManager.ScopedTaskRecord> all =
                    workspaceManager.listTaskRecordsForMaintenance(parentAgentId);
            Instant threshold = sweepTime.minus(orphanTimeout);
            for (WorkspaceManager.ScopedTaskRecord scoped : all) {
                TaskRecord record = scoped.record();
                if (record.getStatus() == null || record.getStatus().isTerminal()) {
                    continue;
                }
                if (record.isAgentProtocolTransport()) {
                    // Remote tasks handle their own liveness via polling
                    continue;
                }
                Instant lastUpdated = record.getLastUpdatedAt();
                // A task is stale as soon as it reaches the timeout boundary. Besides matching
                // the timeout contract, this avoids leaving a zero-timeout task RUNNING when the
                // system clock returns the same instant for its last update and this sweep.
                if (lastUpdated == null || lastUpdated.isAfter(threshold)) {
                    continue;
                }
                String sid = record.getParentSessionId();
                String tid = record.getTaskId();
                // Skip if this node still has an active local future — heartbeat is live.
                LocalTaskKey key = localKey(scoped.context(), sid, tid);
                BackgroundTask local = localTasks.get(key);
                if (local != null && !local.isCompleted()) {
                    continue;
                }
                RuntimeContext updateRc = scoped.context();
                long staleSecs = Duration.between(lastUpdated, sweepTime).getSeconds();
                String orphanMsg =
                        String.format(
                                "executor lost: no heartbeat for %d seconds (last updated: %s)",
                                staleSecs, lastUpdated);
                if (workspaceManager.failOrphanedTask(
                        updateRc, parentAgentId, sid, tid, threshold, orphanMsg)) {
                    log.warn(
                            "Orphaned task {} (session {}) last updated {}s ago, marked FAILED",
                            tid,
                            sid,
                            staleSecs);
                }
            }
        } catch (Exception e) {
            log.warn("Orphan sweeper encountered an error: {}", e.getMessage());
        }
    }

    // ---- private helpers ----

    private record LocalTaskKey(List<String> namespace, String sessionId, String taskId) {}

    /**
     * Local cancellation intent and the worker it may interrupt. Kept in memory so the worker can
     * tell its own cancellation from a task failure even when the workspace write was lost, and
     * so a cancel arriving before the worker starts still stops it.
     */
    private static final class LocalRun {
        private Thread worker;
        private boolean started;
        private boolean closed;
        private boolean cancelled;
        private boolean interrupted;

        /**
         * Returns false when the task was cancelled, or its handle completed, before the worker
         * started.
         */
        synchronized boolean start(Thread thread) {
            if (cancelled || closed) return false;
            started = true;
            worker = thread;
            return true;
        }

        /**
         * Called when the handle completes. Returns true when no worker has started, in which case
         * none ever will and the run can be dropped; a started worker unregisters on exit.
         */
        synchronized boolean closeIfUnstarted() {
            if (started) return false;
            closed = true;
            return true;
        }

        synchronized void cancel() {
            cancelled = true;
            if (worker != null && !interrupted) {
                interrupted = true;
                worker.interrupt();
            }
        }

        /**
         * Called by the worker once the supplier returns. No interrupt is sent after this, so a
         * later task reusing the executor thread is never interrupted.
         */
        synchronized void finish() {
            worker = null;
            if (interrupted) Thread.interrupted();
        }

        synchronized boolean isCancelled() {
            return cancelled;
        }
    }

    private LocalTaskKey localKey(RuntimeContext rc, String sessionId, String taskId) {
        return new LocalTaskKey(
                workspaceManager.taskStorageNamespace(rc, parentAgentId, sessionId),
                sessionId,
                taskId);
    }

    private void persistRecord(RuntimeContext rc, String sessionId, TaskRecord record) {
        try {
            workspaceManager.writeTaskRecord(rc, parentAgentId, sessionId, record);
        } catch (Exception e) {
            log.warn(
                    "Failed to persist task record {} for session {}: {}",
                    record.getTaskId(),
                    sessionId,
                    e.getMessage());
        }
    }

    /**
     * Checks for an earlier cancellation and writes RUNNING under the same lock as {@link
     * #persistCancellation}, so a worker cannot restore RUNNING over a landed cancellation.
     *
     * @return false when cancellation was already requested and the supplier must not run
     */
    private synchronized boolean startLocalRun(RuntimeContext rc, String sessionId, String taskId) {
        Optional<TaskRecord> latest =
                workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
        if (latest.isPresent() && latest.get().isCancelRequested()) {
            return false;
        }
        updateStatus(rc, sessionId, taskId, TaskStatus.RUNNING, null, null);
        return true;
    }

    /**
     * Interrupts the worker running a local task. A subagent blocked in {@code Mono.block()}
     * cancels its upstream subscription when interrupted, so it stops issuing model and tool
     * calls.
     */
    private void interruptLocalRun(LocalTaskKey key) {
        LocalRun run = localRuns.get(key);
        if (run != null) run.cancel();
    }

    // Serialize local status changes with cancellation. Otherwise a worker starting between
    // cancellation's read and write can restore RUNNING before completion listeners run.
    private synchronized Optional<TaskRecord> persistCancellation(
            RuntimeContext rc, String sessionId, String taskId) {
        Optional<TaskRecord> existing =
                workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
        existing.ifPresent(
                record -> {
                    record.setCancelRequested(true);
                    if (!record.getStatus().isTerminal()) record.setStatus(TaskStatus.CANCELLED);
                    persistRecord(rc, sessionId, record);
                });
        return existing;
    }

    /**
     * Returns the status on record after the call: the existing status when a guard applies or
     * {@link WorkspaceManager#writeTaskRecord} fails, {@code status} once the write lands, or
     * {@code null} when no record is readable.
     */
    private synchronized TaskStatus updateStatus(
            RuntimeContext rc,
            String sessionId,
            String taskId,
            TaskStatus status,
            String result,
            String error) {
        Optional<TaskRecord> existing =
                workspaceManager.readTaskRecord(rc, parentAgentId, sessionId, taskId);
        // Guard 1: terminal states are immutable — never overwrite COMPLETED, FAILED, or CANCELLED
        // with any other status. This prevents a late COMPLETED/FAILED write from a still-running
        // thread from clobbering a CANCELLED status set concurrently by cancelTask().
        if (existing.isPresent()
                && existing.get().getStatus() != null
                && existing.get().getStatus().isTerminal()) {
            return existing.get().getStatus();
        }
        // Guard 2: if cancellation has been requested but the workspace record has not yet reached
        // a terminal state (e.g. heartbeat races cancelTask()), refuse to persist non-terminal
        // updates. This stops the heartbeat from writing RUNNING back over a record whose
        // cancelRequested flag was just set by cancelTask().
        if (!status.isTerminal() && existing.isPresent() && existing.get().isCancelRequested()) {
            return existing.get().getStatus();
        }
        TaskRecord record =
                existing.orElseGet(
                        () -> {
                            TaskRecord r = new TaskRecord();
                            r.setTaskId(taskId);
                            r.setParentAgentId(parentAgentId);
                            r.setParentSessionId(sessionId);
                            return r;
                        });
        record.setStatus(status);
        if (result != null) {
            record.setResult(result);
        }
        if (error != null) {
            record.setErrorMessage(error);
        }
        persistRecord(rc, sessionId, record);
        // writeTaskRecord is best-effort: storage failures are logged and swallowed, so only a
        // read-back proves which status the task now exposes.
        return workspaceManager
                .readTaskRecord(rc, parentAgentId, sessionId, taskId)
                .map(TaskRecord::getStatus)
                .orElse(null);
    }

    /**
     * Persists a terminal state and reports the status that is actually on record. When
     * cancellation races a settlement, {@link #updateStatus} keeps the record's CANCELLED status,
     * so the callback must also report CANCELLED — announcing FAILED for a task the user just
     * cancelled would invite the parent agent to retry it. When the terminal write does not land,
     * no terminal status is announced: the result of a completed task exists only in memory and is
     * handed over with the on-record status, while an unrecorded failure or cancellation has
     * nothing to deliver and stays silent.
     */
    private void settleAndNotify(
            RuntimeContext rc,
            String sessionId,
            String taskId,
            String subAgentId,
            TaskStatus status,
            String result,
            String errorMessage,
            Boolean wakeOnCompletion) {
        TaskStatus effective = updateStatus(rc, sessionId, taskId, status, result, errorMessage);
        if (effective == null) {
            log.warn(
                    "Task {} settlement notification withheld for session {}: no record is"
                            + " readable",
                    taskId,
                    sessionId);
            return;
        }
        if (!effective.isTerminal()) {
            log.warn(
                    "Task {} status {} was not persisted for session {} (on record: {})",
                    taskId,
                    status,
                    sessionId,
                    effective);
            if (status == TaskStatus.COMPLETED) {
                fireCompletionCallback(
                        rc,
                        taskId,
                        subAgentId,
                        sessionId,
                        effective,
                        result,
                        null,
                        wakeOnCompletion);
            }
            return;
        }
        boolean asPersisted = effective == status;
        fireCompletionCallback(
                rc,
                taskId,
                subAgentId,
                sessionId,
                effective,
                asPersisted ? result : null,
                asPersisted ? errorMessage : null,
                wakeOnCompletion);
    }

    private void markCancelled(RuntimeContext rc, String sessionId, String taskId) {
        updateStatus(rc, sessionId, taskId, TaskStatus.CANCELLED, null, null);
    }

    /**
     * Creates a synthetic {@link BackgroundTask} from a persisted {@link TaskRecord}. The future
     * is already-completed (or failed/cancelled) to reflect the stored terminal status.
     */
    private BackgroundTask syntheticTask(RuntimeContext rc, TaskRecord record) {
        CompletableFuture<String> future;
        switch (record.getStatus()) {
            case COMPLETED -> future = CompletableFuture.completedFuture(record.getResult());
            case FAILED -> {
                future = new CompletableFuture<>();
                future.completeExceptionally(
                        new RuntimeException(
                                record.getErrorMessage() != null
                                        ? record.getErrorMessage()
                                        : "Task failed"));
            }
            case CANCELLED -> {
                future = new CompletableFuture<>();
                future.cancel(false);
            }
            default -> {
                if (record.isAgentProtocolTransport()
                        && record.getRemoteBaseUrl() != null
                        && !record.getStatus().isTerminal()) {
                    // Cache in localTasks so repeated calls to getTask/listTasks don't spawn
                    // multiple concurrent pollers for the same remote task.
                    String sid =
                            record.getParentSessionId() != null ? record.getParentSessionId() : "";
                    LocalTaskKey lk = localKey(rc, sid, record.getTaskId());
                    RuntimeContext capturedRc = rc != null ? rc : RuntimeContext.empty();
                    RuntimeContext completionContext =
                            Boolean.TRUE.equals(record.getCompletionCallbackSuppressed())
                                    ? RuntimeContext.builder(capturedRc)
                                            .put(SUPPRESS_COMPLETION_CALLBACK, true)
                                            .build()
                                    : capturedRc;
                    TaskRunSpec.RemoteTaskRunSpec remote =
                            new TaskRunSpec.RemoteTaskRunSpec(
                                    record.getRemoteBaseUrl(),
                                    record.getRemoteHeaders(),
                                    record.getSubAgentId(),
                                    "",
                                    RemoteSubmitContext.empty(),
                                    record.getWakeOnCompletion());
                    BackgroundTask cached =
                            localTasks.computeIfAbsent(
                                    lk,
                                    k -> {
                                        CompletableFuture<String> f =
                                                CompletableFuture.supplyAsync(
                                                        () ->
                                                                runRemoteTask(
                                                                        completionContext,
                                                                        sid,
                                                                        record.getTaskId(),
                                                                        record.getSubAgentId(),
                                                                        remote,
                                                                        false),
                                                        executor);
                                        return new BackgroundTask(
                                                record.getTaskId(), record.getSubAgentId(), f);
                                    });
                    localTaskSessionIds.putIfAbsent(lk, sid);
                    localTaskContexts.putIfAbsent(lk, capturedRc);
                    return cached;
                } else {
                    // PENDING or RUNNING but no local future — cross-node local task.
                    future = new CompletableFuture<>();
                }
            }
        }
        return new BackgroundTask(record.getTaskId(), record.getSubAgentId(), future);
    }

    private void fireCompletionCallback(
            RuntimeContext rc,
            String taskId,
            String subAgentId,
            String sessionId,
            TaskStatus status,
            String result,
            String errorMessage,
            Boolean wakeOnCompletion) {
        TaskCompletionCallback cb = this.completionCallback;
        if (cb == null
                || (rc != null && Boolean.TRUE.equals(rc.get(SUPPRESS_COMPLETION_CALLBACK)))) {
            return;
        }
        try {
            cb.onSettled(
                    rc,
                    taskId,
                    subAgentId,
                    sessionId,
                    status,
                    result,
                    errorMessage,
                    wakeOnCompletion);
        } catch (Exception e) {
            log.warn("TaskCompletionCallback failed for task {}: {}", taskId, e.getMessage(), e);
        }
    }
}
