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
package io.agentscope.extensions.agentprotocol;

import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.protocol.RemoteConfirmDecision;
import io.agentscope.harness.agent.subagent.protocol.RemotePendingConfirm;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Agent Protocol control plane: accepts a submission, resumes a paused turn, cancels a task, and
 * answers status queries.
 *
 * <p>This class is the seam between HTTP and the four things that outlive a request. It owns the
 * decision points; the mechanics live in three collaborators:
 *
 * <ul>
 *   <li>{@link ProtocolTaskRecords} — every write to a task record, plus the two reads that settle a
 *       dead run or an abandoned pause;
 *   <li>{@link ProtocolTaskRun} — one execution: lease renewal, cancellation, the agent call;
 *   <li>{@link ProtocolTaskView} — the JSON a client sees.
 * </ul>
 *
 * <p>Why the seams sit there: a submission is a transaction over three collaborators (record,
 * submission metadata, session ownership) and must decide in one place what a rejection means; an
 * execution is a long-lived background job with its own timers; a projection changes when the wire
 * format changes, not when the coordination protocol does. Splitting along those lines keeps each
 * file readable without inventing a layer that only forwards calls.
 *
 * <p><b>What a deployment must provide.</b> The collaborators default to process-local
 * implementations. A multi-instance deployment needs two of them shared — the record repository and
 * the run registry — and {@code agent-protocol.sweep-interval-ms} to turn on the optional convergence
 * timer. A single process needs neither.
 *
 * <p><b>Resume across instances</b> additionally requires the agent's session state to be reachable
 * there, i.e. a shared workspace or a persistent store. The same holds for a continuation: the
 * session it reuses is stored on the task record, so the repository must be shared for another
 * instance to resolve it.
 */
public final class AgentProtocolTaskStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AgentProtocolTaskStore.class);

    /**
     * Error reported for a task settled by a reader because it had no live run lease. Kept here so
     * existing call sites keep compiling; the value lives with the repair that writes it.
     */
    static final String OWNER_LOST_ERROR = ProtocolTaskRecords.OWNER_LOST_ERROR;

    private static final long RESUME_LEASE_POLL_MS = 10L;

    /**
     * Threads backing lease renewal and cancellation polling, derived from the machine rather than
     * fixed.
     *
     * <p>Both jobs are one scheduled task per running run, and both call a shared registry over the
     * network when one is configured, so a fixed small pool becomes the throughput ceiling: a slow
     * renewal queues behind the others, the lease expires, and the read-side repair settles a task
     * that is still running. With {@code n} threads and {@code p} renewals per second per task, the
     * supported concurrency is roughly {@code n / (p * renewalLatency)} — the pool has to grow with
     * the deployment, not stay at two.
     */
    private static final int SCHEDULER_THREADS =
            Math.max(4, Math.min(32, Runtime.getRuntime().availableProcessors()));

    private final AtomicProtocolTaskRepository repository;
    private final AgentProtocolEventBus eventBus;
    private final ProtocolTaskContextStore contextStore;
    private final ProtocolSessionRegistry sessionRegistry;
    private final ProtocolTaskRunRegistry runRegistry;
    private final AgentProtocolProperties properties;
    private final ProtocolTaskRecords records;
    private final ProtocolTaskRun run;
    private final ProtocolTaskView view;
    private final Duration leaseTtl;
    private final long resumeLeaseWaitMs;

    private final ExecutorService executor =
            Executors.newCachedThreadPool(
                    r -> {
                        Thread t = new Thread(r);
                        t.setDaemon(true);
                        t.setName("agent-protocol-task-" + t.getId());
                        return t;
                    });

    /**
     * Renews the leases of all live runs. More than one thread because a shared registry answers
     * {@code renew} over the network: a single slow renewal must not delay the heartbeat of every
     * other task, which would let their leases expire and be taken over while still running.
     */
    private final ScheduledExecutorService leaseHeartbeat =
            Executors.newScheduledThreadPool(
                    SCHEDULER_THREADS,
                    r -> {
                        Thread t = new Thread(r);
                        t.setDaemon(true);
                        t.setName("agent-protocol-lease-heartbeat");
                        return t;
                    });

    /**
     * Reads the cancellation intent of every live run.
     *
     * <p>Separate from {@link #leaseHeartbeat} because the periods differ by an order of magnitude:
     * sharing its threads with a poll that fires every {@code cancel-check-interval-ms} would let
     * the poll starve lease renewal, and a starved renewal costs a live run its ownership.
     */
    private final ScheduledExecutorService cancelWatcher =
            Executors.newScheduledThreadPool(
                    SCHEDULER_THREADS,
                    r -> {
                        Thread t = new Thread(r);
                        t.setDaemon(true);
                        t.setName("agent-protocol-cancel-watch");
                        return t;
                    });

    public AgentProtocolTaskStore(
            AgentFactory agentFactory,
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties) {
        this(agentFactory, taskRepository, eventBus, properties, List.of());
    }

    public AgentProtocolTaskStore(
            AgentFactory agentFactory,
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties,
            List<RuntimeContextCustomizer> runtimeContextCustomizers) {
        this(
                agentFactory,
                taskRepository,
                eventBus,
                properties,
                runtimeContextCustomizers,
                InMemoryProtocolTaskRunRegistry.inMemory(),
                BaseStoreProtocolTaskContextStore.inMemory(),
                BaseStoreProtocolSessionRegistry.inMemory());
    }

    /** Keeps the process-local session registry, i.e. a single-instance deployment. */
    public AgentProtocolTaskStore(
            AgentFactory agentFactory,
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties,
            List<RuntimeContextCustomizer> runtimeContextCustomizers,
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskContextStore contextStore) {
        this(
                agentFactory,
                taskRepository,
                eventBus,
                properties,
                runtimeContextCustomizers,
                runRegistry,
                contextStore,
                BaseStoreProtocolSessionRegistry.inMemory());
    }

    /**
     * @param runRegistry execution ownership and cancellation; must be shared across instances to
     *     coordinate {@code submit}, {@code resume} and {@code cancel}
     * @param contextStore submission metadata re-read on {@code resume}; must be shared for a
     *     {@code resume} served elsewhere to keep {@code detail} and {@code user_id}
     * @param sessionRegistry ownership record for client-named sessions; must be shared for a
     *     session opened on one instance to be verifiable on another
     */
    public AgentProtocolTaskStore(
            AgentFactory agentFactory,
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties,
            List<RuntimeContextCustomizer> runtimeContextCustomizers,
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskContextStore contextStore,
            ProtocolSessionRegistry sessionRegistry) {
        Objects.requireNonNull(agentFactory, "agentFactory");
        this.repository =
                AtomicProtocolTaskRepository.adapt(
                        Objects.requireNonNull(taskRepository, "taskRepository"));
        this.eventBus = eventBus != null ? eventBus : new AgentProtocolTaskEventBus();
        this.properties = properties != null ? properties : new AgentProtocolProperties();
        List<RuntimeContextCustomizer> customizers =
                runtimeContextCustomizers == null
                        ? List.of()
                        : List.copyOf(runtimeContextCustomizers);
        this.runRegistry = Objects.requireNonNull(runRegistry, "runRegistry");
        this.contextStore = Objects.requireNonNull(contextStore, "contextStore");
        this.sessionRegistry =
                sessionRegistry != null
                        ? sessionRegistry
                        : BaseStoreProtocolSessionRegistry.inMemory();
        warnOnSplitCollaborators(
                this.repository,
                this.eventBus,
                runRegistry,
                this.contextStore,
                this.sessionRegistry);
        this.leaseTtl = Duration.ofMillis(Math.max(1_000L, this.properties.getRunLeaseTtlMs()));
        Duration heartbeatInterval =
                Duration.ofMillis(
                        Math.max(
                                250L,
                                Math.min(
                                        this.properties.getRunHeartbeatIntervalMs(),
                                        leaseTtl.toMillis() / 2)));
        // A shared registry answers over the network, so this must not run per event. A
        // non-positive interval disables polling: a deployment that never cancels over the protocol
        // should not pay two registry reads per second per running task. Cancellation then only
        // takes effect through the per-event fast path, which is why the default stays on.
        long configuredCancelCheck = this.properties.getCancelCheckIntervalMs();
        long cancelCheckIntervalMs =
                configuredCancelCheck <= 0 ? 0L : Math.max(50L, configuredCancelCheck);
        Duration confirmTimeout =
                Duration.ofMillis(Math.max(1_000L, this.properties.getConfirmTimeoutMs()));
        long configuredRunTimeout = this.properties.getRunTimeoutMs();
        Duration runTimeout =
                configuredRunTimeout <= 0 ? Duration.ZERO : Duration.ofMillis(configuredRunTimeout);
        this.resumeLeaseWaitMs =
                Math.min(30_000L, Math.max(100L, this.properties.getResumeLeaseWaitMs()));

        this.records =
                new ProtocolTaskRecords(
                        this.repository,
                        this.contextStore,
                        this.runRegistry,
                        this.eventBus,
                        this.properties,
                        leaseTtl,
                        confirmTimeout);
        this.run =
                new ProtocolTaskRun(
                        agentFactory,
                        this.eventBus,
                        this.properties,
                        customizers,
                        this.runRegistry,
                        this.contextStore,
                        this.records,
                        executor,
                        leaseHeartbeat,
                        cancelWatcher,
                        leaseTtl,
                        heartbeatInterval,
                        cancelCheckIntervalMs,
                        runTimeout);
        this.view = new ProtocolTaskView(this.records, this.repository, this.runRegistry);
    }

    /** Single-instance defaults: local event bus, in-memory registry, metadata and session tables. */
    public AgentProtocolTaskStore(
            AgentFactory agentFactory, ProtocolTaskRepository taskRepository) {
        this(
                agentFactory,
                taskRepository,
                new AgentProtocolTaskEventBus(),
                new AgentProtocolProperties());
    }

    /** Convenience for one fixed agent serving every task. */
    public AgentProtocolTaskStore(
            HarnessAgent harnessAgent, ProtocolTaskRepository taskRepository) {
        this(AgentFactory.fixed(harnessAgent), taskRepository);
    }

    /** The event bus runs publish to; exposed so a test or a probe can subscribe. */
    public AgentProtocolEventBus eventBus() {
        return eventBus;
    }

    /** Submits a task in an isolated session named after its own id. */
    public void submit(String taskId, String agentId, String input) {
        submit(taskId, agentId, input, Map.of());
    }

    /**
     * Accepts a task and starts it asynchronously.
     *
     * <p>The session comes from {@code context.session_id} when the caller names one; otherwise it is
     * the task id, which isolates the submission. A named session is verified against its owner pair
     * (user, agent) on every use, so another user cannot open a conversation in a namespace that is
     * not theirs.
     *
     * <p>The record, the submission metadata and the session pointer are written in that order, and
     * any later step failing unwinds the earlier ones — the run only starts once all three exist,
     * because a resume needs all three.
     *
     * @throws IllegalStateException if this task id already finished, or another turn still owns the
     *     session or is awaiting confirmation (HTTP 409)
     * @throws IllegalArgumentException if the session belongs to another user or agent (HTTP 400)
     */
    public void submit(String taskId, String agentId, String input, Map<String, Object> context) {
        Optional<TaskRecord> existing = repository.find(taskId);
        if (existing.isPresent()) {
            TaskRecord record = existing.get();
            if (record.getStatus().isTerminal()) {
                throw new TaskAlreadyFinishedException(taskId);
            }
            if (record.isAwaitingConfirm()) {
                // A submission without context.session_id runs in a session named after its own
                // task id, and the current-turn pointer is never written for such a session. The
                // pause still owns that conversation, so reject the repeat here: createTask would
                // otherwise drop the confirmations it is waiting for, restarting a turn nobody can
                // answer.
                throw new SessionAwaitingConfirmException(
                        ProtocolTaskView.sessionIdOf(record),
                        taskId,
                        records.confirmDeadline(record));
            }
        }
        Optional<ProtocolTaskLease> acquired =
                runRegistry.tryAcquire(ProtocolTaskLeases.taskKey(taskId), leaseTtl);
        if (acquired.isEmpty()) {
            // A live run owns the task; a repeated submit must not start a second one.
            return;
        }
        ProtocolTaskLease taskLease = acquired.get();
        ProtocolTaskLease sessionLease = null;
        boolean started = false;
        try {
            // No second terminal check here: createTask below refuses anything that is not
            // pending, and it reports the same 409 from the record it actually read — one fewer
            // full read of the control plane on the path every submission takes.
            ProtocolTaskContext ctx = ProtocolTaskContext.from(context);
            String sessionId = resolveSessionId(taskId, agentId, ctx);
            requireSessionNotAwaitingConfirm(sessionId);
            sessionLease = acquireSession(sessionId, taskId);
            final List<ProtocolTaskLease> runLeases =
                    ProtocolTaskLeases.both(taskLease, sessionLease);

            TaskRecord pending = records.newRecord(taskId, agentId, sessionId, ctx);
            pending.setStatus(TaskStatus.PENDING);
            if (!records.createTask(pending)) {
                throw records.isTerminal(taskId)
                        ? new TaskAlreadyFinishedException(taskId)
                        : new IllegalStateException("task record is no longer pending: " + taskId);
            }
            // Retained only once the control-plane record exists: when the persist above fails the
            // run never starts, and an entry written first would be left behind forever.
            contextStore.save(taskId, ctx);
            // Bound before the run starts, and only here: a turn that later pauses is already the
            // session's current turn, so no pause-time write has to be relied on. A submission
            // without a client-named session gets its own id as the session, which nobody can
            // share, so there is nothing to point at and no entry to accumulate.
            if (!sessionId.equals(taskId)) {
                sessionRegistry.bindCurrentTurn(sessionId, taskId);
            }

            run.schedule(taskId, agentId, input, ctx, null, runLeases, sessionId);
            started = true;
        } finally {
            if (!started) {
                contextStore.clear(taskId);
                ProtocolTaskLeases.release(runRegistry, taskLease, sessionLease);
            }
        }
    }

    /**
     * Resolves the session one run executes in.
     *
     * <p>A caller-named session wins: the value travels with the submission so a follow-up lands in
     * the conversation it names, without the caller having to remember a task id. The first use
     * registers the owner pair (user, agent), and every later use is verified against it — a
     * mismatch is rejected instead of silently opening an empty conversation in another namespace.
     *
     * <p>Without {@code context.session_id} the session is the task's own id, which keeps every
     * submission isolated. That is also what a client written before sessions existed gets.
     *
     * @throws IllegalArgumentException if the session belongs to another user or agent
     */
    private String resolveSessionId(String taskId, String agentId, ProtocolTaskContext ctx) {
        String requested = ctx.sessionId();
        if (requested == null || requested.isBlank()) {
            return taskId;
        }
        String sessionId = requested.trim();
        sessionRegistry.registerOrVerify(sessionId, ctx.userId(), agentId, ctx.parentAgentId());
        return sessionId;
    }

    /**
     * Claims {@code taskId} for a resume, waiting briefly while the paused run is still unwinding.
     *
     * <p>A pause is written before the run hands its leases back, so that no submission can slip into
     * the session in between. The other side of that ordering is this wait: a client that reacts to
     * the record can arrive while the previous run still holds the lease. That run is finishing, not
     * running, so waiting is correct — but only for a bounded time, and only when the record really
     * is paused. A lease held by a task that is not paused belongs to a live run and fails
     * immediately.
     *
     * @throws IllegalStateException when the task stays owned by a live run
     */
    private ProtocolTaskLease acquireForResume(String taskId) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resumeLeaseWaitMs);
        while (true) {
            Optional<ProtocolTaskLease> acquired =
                    runRegistry.tryAcquire(ProtocolTaskLeases.taskKey(taskId), leaseTtl);
            if (acquired.isPresent()) {
                return acquired.get();
            }
            boolean unwinding =
                    repository.find(taskId).map(TaskRecord::isAwaitingConfirm).orElse(false);
            if (!unwinding || System.nanoTime() >= deadline) {
                throw new IllegalStateException("task run is in progress: " + taskId);
            }
            try {
                Thread.sleep(RESUME_LEASE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for task " + taskId, e);
            }
        }
    }

    /**
     * Refuses a submission while the session's previous turn is still paused for confirmation.
     *
     * <p>A paused turn owns its session even though it holds no lease: the decisions it waits for
     * were produced against the state it paused in, so letting another turn advance that state first
     * would apply them to a conversation that moved on. The caller's escape hatch is to cancel the
     * pending task, which releases the session.
     *
     * @throws SessionAwaitingConfirmException when the pause is still live
     */
    private void requireSessionNotAwaitingConfirm(String sessionId) {
        Optional<String> current = sessionRegistry.currentTurn(sessionId);
        if (current.isEmpty()) {
            return;
        }
        Optional<TaskRecord> previous = repository.find(current.get());
        if (previous.isEmpty() || !previous.get().isAwaitingConfirm()) {
            // The pointer names a finished turn, or one whose record is gone: the session is free.
            return;
        }
        TaskRecord paused = previous.get();
        java.time.Instant deadline = records.confirmDeadline(paused);
        if (deadline != null && deadline.isAfter(java.time.Instant.now())) {
            throw new SessionAwaitingConfirmException(sessionId, paused.getTaskId(), deadline);
        }
        if (!records.settleConfirmTimeout(paused.getTaskId())) {
            // Someone is resuming it right now; the deadline expired but the turn still owns the
            // session until that attempt settles it.
            throw new SessionAwaitingConfirmException(sessionId, paused.getTaskId(), deadline);
        }
    }

    /**
     * Takes the writer slot for {@code sessionId}: one run per conversation at a time.
     *
     * <p>This is a second, coarser lease than the per-task one. The task lease answers "is this
     * submission already running", which is not enough once several task ids can share a session:
     * two concurrent turns would both hold their own task lease and interleave their writes.
     *
     * @throws SessionBusyException when another run currently owns the session
     */
    private ProtocolTaskLease acquireSession(String sessionId, String taskId) {
        Optional<ProtocolTaskLease> held =
                runRegistry.tryAcquire(ProtocolTaskLeases.sessionKey(sessionId), leaseTtl);
        if (held.isEmpty()) {
            throw new SessionBusyException(sessionId, taskId);
        }
        return held.get();
    }

    /**
     * Resumes a task paused for HITL confirmation with the given decisions.
     *
     * <p>The {@code awaiting_confirm} record is the pause signal: the paused run persists it before
     * it stops and releases its lease, so a client may legitimately call this while that run is
     * still unwinding (a fast poll of {@link #snapshot} or the REQUIRE_CONFIRM event lands in that
     * window). The record, re-validated after the lease is taken, is therefore what decides; the
     * lease is what keeps two instances from starting the next run at the same time.
     *
     * @throws IllegalStateException if another run holds the task, or it is not awaiting confirmation
     * @throws SessionBusyException if the session still has a running turn; the task stays awaiting
     *     confirmation, so the same call succeeds once that turn finishes
     */
    public void resume(String taskId, List<RemoteConfirmDecision> decisions) {
        if (!properties.isHitlEnabled()) {
            throw new IllegalStateException("HITL is disabled on this server");
        }
        ProtocolTaskLease taskLease = acquireForResume(taskId);
        ProtocolTaskLease sessionLease = null;
        boolean started = false;
        try {
            Optional<TaskRecord> existing = repository.find(taskId);
            if (existing.isEmpty() || !existing.get().isAwaitingConfirm()) {
                throw new IllegalStateException("task is not awaiting confirmation: " + taskId);
            }
            TaskRecord rec = existing.get();

            List<RemotePendingConfirm> pending =
                    rec.getPendingConfirms() != null ? rec.getPendingConfirms() : List.of();
            List<io.agentscope.core.event.ConfirmResult> confirmResults =
                    run.toConfirmResults(pending, decisions);

            String agentId = rec.getSubAgentId();
            String dummyInput = ""; // resume uses confirm metadata, not a new user prompt
            String sessionId = ProtocolTaskView.sessionIdOf(rec);
            if (records.confirmExpired(rec)) {
                // The deadline passed while the client was deciding. Settle it here rather than
                // resuming a turn nobody bounded.
                records.endTimedOutTurn(taskId, rec);
                throw new IllegalStateException("confirmation timed out: " + taskId);
            }
            // Claim the session before the record stops reading as awaiting_confirm: a busy session
            // is transient, so a rejected resume must leave the task resumable. Persisting first
            // would strand a RUNNING record that no run ever settles.
            sessionLease = acquireSession(sessionId, taskId);

            records.update(
                            taskId,
                            current -> {
                                if (!current.isAwaitingConfirm()) {
                                    throw new IllegalStateException(
                                            "task is not awaiting confirmation: " + taskId);
                                }
                                if (records.confirmExpired(current)) {
                                    throw new IllegalStateException(
                                            "confirmation timed out: " + taskId);
                                }
                                current.setAwaitingConfirm(false);
                                current.setPausedAt(null);
                                current.setPendingConfirms(null);
                                current.setStatus(TaskStatus.RUNNING);
                                return Optional.of(current);
                            })
                    .orElseThrow(
                            () ->
                                    new IllegalStateException(
                                            "task is not awaiting confirmation: " + taskId));

            ProtocolTaskContext ctx = submitContext(taskId);
            run.schedule(
                    taskId,
                    agentId,
                    dummyInput,
                    ctx,
                    confirmResults,
                    ProtocolTaskLeases.both(taskLease, sessionLease),
                    sessionId);
            started = true;
        } finally {
            if (!started) {
                ProtocolTaskLeases.release(runRegistry, taskLease, sessionLease);
            }
        }
    }

    /**
     * Submission metadata for {@code taskId}. A shared {@link ProtocolTaskContextStore} keeps it
     * across instances; when an implementation no longer has it (expiry, restart) the run still
     * proceeds with the documented defaults rather than failing a resume the client cannot retry
     * differently.
     */
    private ProtocolTaskContext submitContext(String taskId) {
        Optional<ProtocolTaskContext> stored = contextStore.find(taskId);
        if (stored.isEmpty()) {
            log.warn(
                    "No submit context retained for task {}; resuming with default detail and no"
                            + " user identity",
                    taskId);
            return ProtocolTaskContext.empty();
        }
        return stored.get();
    }

    /**
     * Requests cancellation. The intent reaches the instance that owns the run, which stops
     * cooperatively; the terminal {@code CANCELLED} record is written here, so the task already reads
     * as cancelled for any client on any instance.
     */
    public void cancel(String taskId) {
        ProtocolTaskRunRegistry.CancelRequestResult result =
                runRegistry.requestCancel(ProtocolTaskLeases.taskKey(taskId));
        if (result == ProtocolTaskRunRegistry.CancelRequestResult.NOT_RECORDED) {
            throw new IllegalStateException(
                    "failed to persist cancellation intent for task " + taskId);
        }
        records.markCancelled(taskId);
        eventBus.complete(taskId);
        contextStore.clear(taskId);
        if (result == ProtocolTaskRunRegistry.CancelRequestResult.NO_LIVE_RUN) {
            log.debug("Cancellation recorded for task {} with no live run", taskId);
        }
    }

    /** Visible for tests — whether submission metadata is still retained for {@code taskId}. */
    boolean hasSubmitContext(String taskId) {
        return contextStore.find(taskId).isPresent();
    }

    /** Visible for tests — creates a record without starting a run. */
    boolean createTask(TaskRecord pending) {
        return records.createTask(pending);
    }

    /** Visible for tests — the clamped resume lease wait actually used by {@link #resume}. */
    long resumeLeaseWaitMs() {
        return resumeLeaseWaitMs;
    }

    /** Protocol snapshot for {@code taskId}: status, result, error and pending confirmations. */
    public Map<String, Object> snapshot(String taskId) {
        return view.snapshot(taskId);
    }

    /**
     * Blocks until the task reaches a terminal state or the timeout elapses. Does not complete while
     * awaiting confirmation — returns {@code awaiting_confirm} so the client can resume.
     *
     * <p>The stored record is the source of truth, so this works whichever instance runs the task.
     */
    public Map<String, Object> waitFor(String taskId, long timeoutMs) throws Exception {
        return view.waitFor(taskId, timeoutMs);
    }

    /**
     * Settles every open record that no run can settle, and reports how many it converged.
     *
     * <p>This is the same read-side repair {@link #snapshot} performs, applied in bulk so a timer can
     * drive it. It exists because convergence otherwise depends on somebody reading: an instance
     * that dies leaves rows nobody asks about, and a pause nobody answers blocks its session.
     *
     * <p>{@code offset} is not convenience — it is what keeps the sweep honest. Enumeration starts at
     * a caller-chosen position, so a deployment with more open tasks than one batch can walk them
     * across ticks instead of re-examining the same first page forever. A batch of live records would
     * otherwise hide every record behind it.
     *
     * <p>A repository that cannot enumerate throws {@link UnsupportedOperationException}; the timer
     * logs that once instead of every tick.
     *
     * @return how many records were examined, and how many are terminal as a result
     */
    SweepOutcome sweep(int batchSize, int offset) {
        if (batchSize <= 0) {
            return new SweepOutcome(0, 0);
        }
        List<TaskRecord> open =
                repository.list(
                        Set.of(TaskStatus.PENDING, TaskStatus.RUNNING),
                        batchSize,
                        Math.max(0, offset));
        int settled = 0;
        for (TaskRecord record : open) {
            Optional<TaskRecord> after = records.findRepaired(record.getTaskId());
            if (after.isPresent() && after.get().getStatus().isTerminal()) {
                settled++;
            }
        }
        return new SweepOutcome(open.size(), settled);
    }

    /** Convenience for a caller that walks the whole space in one pass. */
    int sweep(int batchSize) {
        return sweep(batchSize, 0).settled();
    }

    /**
     * What one sweep examined and settled.
     *
     * <p>{@code examined} is what tells a caller whether it reached the end of the enumeration: a
     * short page means the next offset is past it, so the cursor can start over.
     */
    record SweepOutcome(int examined, int settled) {}

    /**
     * Stops accepting new runs and interrupts the active ones. Leases are released by the interrupted
     * runs themselves, so another instance can pick the tasks up after the lease TTL.
     */
    @Override
    public void close() {
        leaseHeartbeat.shutdownNow();
        cancelWatcher.shutdownNow();
        executor.shutdownNow();
    }

    static String taskLeaseKey(String taskId) {
        return ProtocolTaskLeases.taskKey(taskId);
    }

    static String sessionLeaseKey(String sessionId) {
        return ProtocolTaskLeases.sessionKey(sessionId);
    }

    /**
     * Reports a collaborator set that disagrees about whether its state is shared.
     *
     * <p>This is a diagnostic, deliberately not a gate. Two facts make a gate impossible to get
     * right: nothing at runtime can prove how many processes read the same store, and no interface
     * can be probed for atomicity — both are properties of the implementation and the deployment,
     * not of the wiring. An earlier version rejected a mixed set, which refused a valid
     * single-process deployment while implying that an all-local set was safe merely because it was
     * consistent. It is not: one process already advances a record from several threads, which is
     * why {@link AtomicProtocolTaskRepository#update} is required for shared deployments.
     *
     * <p>What the wiring does know is the split, and that is what an operator needs to see before
     * meeting it in production. The log names both sides and the consequence of running more than
     * one process with that combination; a single process is unaffected, which is exactly why this
     * cannot be an error.
     */
    private static void warnOnSplitCollaborators(
            ProtocolTaskRepository taskRepository,
            AgentProtocolEventBus eventBus,
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskContextStore contextStore,
            ProtocolSessionRegistry sessionRegistry) {
        List<String> names =
                List.of(
                        "ProtocolTaskRepository",
                        "ProtocolTaskRunRegistry",
                        "ProtocolTaskContextStore",
                        "ProtocolSessionRegistry",
                        "AgentProtocolEventBus");
        boolean[] sharedFlags = {
            taskRepository.isDistributed(),
            runRegistry.isDistributed(),
            contextStore.isDistributed(),
            sessionRegistry.isDistributed(),
            eventBus.isDistributed()
        };

        List<String> shared = new java.util.ArrayList<>();
        List<String> local = new java.util.ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            (sharedFlags[i] ? shared : local).add(names.get(i));
        }
        if (shared.isEmpty() || local.isEmpty()) {
            return;
        }
        log.warn(
                "Agent Protocol collaborators disagree on whether state is shared: shared={},"
                        + " local={}. With more than one process this wiring breaks cross-instance"
                        + " semantics: shared task records next to process-local run leases let two"
                        + " instances start the same task, and a process-local event bus hides"
                        + " events from subscribers on another instance. A single process is"
                        + " unaffected. To complete the wiring, declare a shared"
                        + " ProtocolTaskRunRegistry bean and a shared AgentProtocolEventBus bean"
                        + " (ProtocolStores deliberately covers only the three state"
                        + " collaborators). Whether more than one process serves this"
                        + " protocol is a deployment property the framework cannot verify, so the"
                        + " split is reported instead of rejected.",
                shared,
                local);
    }
}
