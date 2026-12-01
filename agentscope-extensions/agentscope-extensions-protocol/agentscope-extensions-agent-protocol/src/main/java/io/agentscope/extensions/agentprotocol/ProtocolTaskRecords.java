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

import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import io.agentscope.harness.agent.subagent.protocol.RemoteEventType;
import io.agentscope.harness.agent.subagent.protocol.RemotePendingConfirm;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every write to a task record, plus the two reads that are allowed to write.
 *
 * <p>The task record is the only authority on whether a task has ended: leases get taken over and
 * cancellation intents get rewritten, so neither can answer that question. Keeping all record writes
 * in one place makes the rule enforceable by inspection — every transition here goes through {@link
 * AtomicProtocolTaskRepository#update}, whose step returns {@link Optional#empty()} when the
 * transition is no longer allowed.
 *
 * <p>Two methods also <em>settle</em> a record while reading it:
 *
 * <ul>
 *   <li>a pause whose confirmation deadline passed is ended as {@code confirm_timeout};
 *   <li>a task left {@code pending} or {@code running} by an instance that died — no live lease and
 *       untouched for a full lease TTL — is ended as {@code owner_lost}.
 * </ul>
 *
 * <p>That repair is what lets a deployment skip a background reaper: whichever instance is asked
 * first settles the record, and the write is idempotent because a different terminal status is
 * refused. A reaper, when configured, only calls the same method from a timer.
 */
final class ProtocolTaskRecords {

    private static final Logger log = LoggerFactory.getLogger(ProtocolTaskRecords.class);

    /**
     * Error reported for a task settled by a reader because it had no live run lease. Clients treat
     * it as any other failed task; the text tells operators what happened.
     */
    static final String OWNER_LOST_ERROR =
            "owner_lost: run lease expired and no instance took the task over";

    private final AtomicProtocolTaskRepository repository;
    private final ProtocolTaskContextStore contextStore;
    private final ProtocolTaskRunRegistry runRegistry;
    private final AgentProtocolEventBus eventBus;
    private final AgentProtocolProperties properties;
    private final Duration leaseTtl;
    private final Duration confirmTimeout;

    /**
     * Task ids whose lease was seen alive, and until when that observation stays safe.
     *
     * <p>Read paths poll this state: every {@code /wait} and {@code snapshot} asks whether a
     * non-terminal record still has an owner, and a run that outlives one lease TTL would otherwise
     * probe a shared registry on every poll. A lease observed at {@code T} cannot expire before
     * {@code T + ttl} (renewal only extends it), so remembering that window cannot hide a dead
     * owner — it only removes probes that would repeat the same answer.
     */
    private final ConcurrentHashMap<String, Long> leaseAliveUntilMs = new ConcurrentHashMap<>();

    ProtocolTaskRecords(
            AtomicProtocolTaskRepository repository,
            ProtocolTaskContextStore contextStore,
            ProtocolTaskRunRegistry runRegistry,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties,
            Duration leaseTtl,
            Duration confirmTimeout) {
        this.repository = repository;
        this.contextStore = contextStore;
        this.runRegistry = runRegistry;
        this.eventBus = eventBus;
        this.properties = properties;
        this.leaseTtl = leaseTtl;
        this.confirmTimeout = confirmTimeout;
    }

    /**
     * Applies one task transition through the repository's atomic update.
     *
     * <p>No process-local lock sits here on purpose. This class is not the only writer — a second
     * store instance in the same JVM, or any component holding the repository bean, writes the same
     * key — so the guarantee has to live in the repository, where every writer pays it.
     */
    Optional<TaskRecord> update(String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
        return repository.update(taskId, step);
    }

    /**
     * Creates the record and reports whether this submission owns it.
     *
     * <p>{@link AtomicProtocolTaskRepository#create} answers the only question that has to be
     * atomic: was
     * the id free? A record that is already terminal is kept as it is — a submission that lost the
     * race to {@code /cancel} or to the read-side repair must not resurrect the task as {@code
     * pending}, which would contradict the terminal answer the client already received. A record
     * that has advanced past {@code pending} is likewise not reset.
     */
    boolean createTask(TaskRecord pending) {
        if (repository.create(pending)) {
            return true;
        }
        // The id is taken. A record that has not left pending belongs to a submission whose process
        // died between writing it and starting the run, so retrying it is the only way it ever
        // progresses; anything further along keeps its stored value.
        return update(
                        pending.getTaskId(),
                        current ->
                                current.getStatus() == TaskStatus.PENDING
                                        ? Optional.of(pending)
                                        : Optional.<TaskRecord>empty())
                .map(stored -> stored.getStatus() == TaskStatus.PENDING)
                .orElse(false);
    }

    boolean updateRunning(String taskId, String agentId) {
        return update(taskId, TaskStatus.RUNNING, null, null, agentId, false, null);
    }

    /**
     * Applies a status transition and reports whether the stored record shows it.
     *
     * <p>A write that is no longer allowed — the record already reached a different terminal status
     * — is dropped inside the step, so the caller can tell "the transition landed" from "another
     * actor won" and avoid publishing an event for a state that was never stored.
     */
    boolean update(
            String taskId,
            TaskStatus status,
            String result,
            String error,
            String agentId,
            boolean awaitingConfirm,
            List<RemotePendingConfirm> pendingConfirms) {
        Optional<TaskRecord> persisted =
                update(
                        taskId,
                        current -> {
                            if (current.getStatus().isTerminal() && current.getStatus() != status) {
                                // Another actor (typically cancel, on any instance) already ended
                                // the task; a late running, completion or failure write must not
                                // overwrite it.
                                log.debug(
                                        "Protocol task {} is already {}; dropping late {} write",
                                        taskId,
                                        current.getStatus(),
                                        status);
                                return Optional.empty();
                            }
                            current.setSubAgentId(
                                    agentId != null ? agentId : current.getSubAgentId());
                            current.setStatus(status);
                            current.setAwaitingConfirm(awaitingConfirm);
                            if (!awaitingConfirm) {
                                // Every transition that leaves the pause clears its clock; a
                                // leftover value would date the next pause to an earlier turn.
                                current.setPausedAt(null);
                            }
                            current.setPendingConfirms(pendingConfirms);
                            if (result != null) {
                                current.setResult(result);
                            }
                            if (error != null) {
                                current.setErrorMessage(error);
                            }
                            current.touch();
                            return Optional.of(current);
                        });
        // Whether the write landed is read off the stored record, not off a flag set inside the
        // step: the repository is allowed to refuse (a terminal status and a recorded cancellation
        // are not overwritten), and only what it stored can answer the question.
        boolean applied =
                persisted
                        .map(
                                stored ->
                                        stored.getStatus() == status
                                                && stored.isAwaitingConfirm() == awaitingConfirm)
                        .orElse(false);
        if (applied && status.isTerminal()) {
            leaseAliveUntilMs.remove(taskId);
            // The submission metadata only serves a resume, and only a task that can still be
            // resumed needs it. Clearing here makes that the rule for every terminal write,
            // including the read-side repair below, which settles a record without a run.
            contextStore.clear(taskId);
        }
        return applied;
    }

    /**
     * Records the awaiting-confirm state on the task record.
     *
     * @return {@code false} when the task reached a terminal state meanwhile (it was cancelled while
     *     pausing), in which case the caller must not advertise a confirmation request
     */
    boolean markAwaitingConfirm(String taskId, List<RemotePendingConfirm> pending) {
        Optional<TaskRecord> persisted =
                update(
                        taskId,
                        current -> {
                            if (current.getStatus().isTerminal()) {
                                log.debug(
                                        "Protocol task {} finished before it could pause", taskId);
                                return Optional.empty();
                            }
                            current.setStatus(TaskStatus.RUNNING);
                            current.setAwaitingConfirm(true);
                            current.setPausedAt(Instant.now());
                            current.setPendingConfirms(pending);
                            current.touch();
                            return Optional.of(current);
                        });
        // Same rule as update(): the stored record answers whether the pause is visible, so a
        // repository that kept a terminal status cannot make this report a pause that is not there.
        return persisted.map(TaskRecord::isAwaitingConfirm).orElse(false);
    }

    /** Marks the task cancelled. The terminal record is written even when no run holds the lease. */
    void markCancelled(String taskId) {
        update(
                taskId,
                current -> {
                    current.setCancelRequested(true);
                    current.setAwaitingConfirm(false);
                    current.setPausedAt(null);
                    current.setPendingConfirms(null);
                    if (!current.getStatus().isTerminal()) {
                        current.setStatus(TaskStatus.CANCELLED);
                    }
                    current.touch();
                    return Optional.of(current);
                });
    }

    /** Whether {@code taskId} is still paused, re-read after the run released its leases. */
    boolean stillAwaitingConfirm(String taskId) {
        return repository.find(taskId).map(TaskRecord::isAwaitingConfirm).orElse(false);
    }

    boolean isTerminal(String taskId) {
        Optional<TaskRecord> existing = repository.find(taskId);
        return existing.isPresent() && existing.get().getStatus().isTerminal();
    }

    /**
     * Reads the record, settling one state that no run can write: a task left {@code running} (or
     * {@code pending}) by an instance that died, with no live lease to finish it.
     *
     * <p>The repair is a read-side write rather than a background sweep: whichever instance is asked
     * first settles it, which needs no extra scheduler and no coordination beyond the repository. It
     * stays safe under concurrency because the write is idempotent and {@link #update} refuses to
     * replace a different terminal state.
     */
    Optional<TaskRecord> findRepaired(String taskId) {
        Optional<TaskRecord> found = repository.find(taskId);
        if (found.isEmpty()) {
            return found;
        }
        if (confirmExpired(found.get())) {
            // A pause that outlived its deadline ends here: the reader that notices it settles the
            // turn, which releases the session for the next submission.
            return settleConfirmTimeout(taskId) ? repository.find(taskId) : found;
        }
        if (!isOrphaned(taskId, found.get())) {
            return found;
        }
        TaskRecord record = found.get();
        log.warn(
                "Protocol task {} has no live run lease and was left {}; marking it failed",
                taskId,
                record.getStatus());
        update(
                taskId,
                TaskStatus.FAILED,
                null,
                OWNER_LOST_ERROR,
                record.getSubAgentId(),
                false,
                null);
        return repository.find(taskId);
    }

    /**
     * Whether a record's run is gone: it is neither terminal nor paused, it has not been touched for
     * at least a full lease TTL, and nobody holds its lease.
     *
     * <p>The TTL check runs first on purpose: it is local and cheap, while {@code find} may be a
     * network round trip on a shared registry, and a record updated within the window cannot be
     * orphaned anyway.
     */
    boolean isOrphaned(String taskId, TaskRecord record) {
        if (record.isAwaitingConfirm()) {
            return false;
        }
        TaskStatus status = record.getStatus();
        if (status != TaskStatus.RUNNING && status != TaskStatus.PENDING) {
            return false;
        }
        Instant updated =
                record.getLastUpdatedAt() != null
                        ? record.getLastUpdatedAt()
                        : record.getCreatedAt();
        if (updated != null && !updated.plus(leaseTtl).isBefore(Instant.now())) {
            return false;
        }
        long now = System.currentTimeMillis();
        Long aliveUntil = leaseAliveUntilMs.get(taskId);
        if (aliveUntil != null) {
            if (aliveUntil > now) {
                return false;
            }
            leaseAliveUntilMs.remove(taskId, aliveUntil);
        }
        boolean held = runRegistry.find(ProtocolTaskLeases.taskKey(taskId)).isPresent();
        if (held) {
            leaseAliveUntilMs.put(taskId, now + leaseTtl.toMillis());
        }
        return !held;
    }

    /**
     * Ends a paused turn whose deadline passed, unless another instance is resuming it.
     *
     * <p>The task lease is what makes this safe to attempt from a read path: a resume that already
     * holds it keeps the turn, and this call reports failure instead of racing it.
     *
     * @return {@code true} when the turn is settled (now or by an earlier caller)
     */
    boolean settleConfirmTimeout(String taskId) {
        Optional<ProtocolTaskLease> acquired =
                runRegistry.tryAcquire(ProtocolTaskLeases.taskKey(taskId), leaseTtl);
        if (acquired.isEmpty()) {
            return false;
        }
        ProtocolTaskLease lease = acquired.get();
        try {
            Optional<TaskRecord> found = repository.find(taskId);
            if (found.isEmpty()) {
                return true;
            }
            TaskRecord record = found.get();
            if (!record.isAwaitingConfirm()) {
                // A resume won the race and already moved the record on.
                return true;
            }
            endTimedOutTurn(taskId, record);
            return true;
        } finally {
            runRegistry.release(lease);
        }
    }

    /** Writes the terminal record for a pause nobody answered, plus its event. */
    void endTimedOutTurn(String taskId, TaskRecord record) {
        String error = confirmTimeoutError();
        if (!update(taskId, TaskStatus.FAILED, null, error, record.getSubAgentId(), false, null)) {
            return;
        }
        RemoteAgentEvent event = new RemoteAgentEvent();
        event.setType(RemoteEventType.RUN_ERROR);
        event.setAgentId(record.getSubAgentId());
        event.setError(error);
        event.setStatus("error");
        eventBus.publish(taskId, event);
        eventBus.complete(taskId);
    }

    String confirmTimeoutError() {
        return "confirm_timeout: no /resume within " + confirmTimeout.toMillis() + " ms";
    }

    /** Whether {@code record} is a pause whose confirmation deadline has passed. */
    boolean confirmExpired(TaskRecord record) {
        if (record == null || !record.isAwaitingConfirm()) {
            return false;
        }
        Instant deadline = confirmDeadline(record);
        return deadline != null && !deadline.isAfter(Instant.now());
    }

    /**
     * Deadline of the pause on {@code record}: when the pause started plus the configured timeout.
     *
     * <p>The record is the only clock that matters. A pause is written by the transition that sets
     * {@code awaitingConfirm}, so its timestamp is exactly when the client was asked — there is no
     * second store to consult, and therefore no chance of the two disagreeing.
     */
    Instant confirmDeadline(TaskRecord record) {
        if (record.getPausedAt() != null) {
            return record.getPausedAt().plus(confirmTimeout);
        }
        // Records written before the field existed carry no pause start; their last write is the
        // best available approximation, and it is exact for the write that entered the pause.
        Instant base =
                record.getLastUpdatedAt() != null
                        ? record.getLastUpdatedAt()
                        : record.getCreatedAt();
        return base == null ? null : base.plus(confirmTimeout);
    }

    /**
     * Builds the record for a new submission.
     *
     * <p>The parent identities default to the protocol's own namespace ({@link
     * AgentProtocolConstants#PROTOCOL_AGENT_ID} / {@link AgentProtocolConstants#PROTOCOL_SESSION_ID}).
     * With {@link AgentProtocolProperties#isUseCallerParentIdentity()} enabled they instead carry the
     * caller's own ids, so a record names the agent and conversation that issued it; the stored
     * location still comes from the repository.
     */
    TaskRecord newRecord(String taskId, String agentId, String sessionId, ProtocolTaskContext ctx) {
        return new TaskRecord(
                taskId,
                agentId != null ? agentId : "default",
                parentAgentIdOf(ctx),
                parentSessionIdOf(ctx),
                sessionId);
    }

    private String parentAgentIdOf(ProtocolTaskContext ctx) {
        String caller = ctx != null ? ctx.parentAgentId() : null;
        return properties.isUseCallerParentIdentity() && caller != null && !caller.isBlank()
                ? caller
                : AgentProtocolConstants.PROTOCOL_AGENT_ID;
    }

    private String parentSessionIdOf(ProtocolTaskContext ctx) {
        String caller = ctx != null ? ctx.parentSessionId() : null;
        return properties.isUseCallerParentIdentity() && caller != null && !caller.isBlank()
                ? caller
                : AgentProtocolConstants.PROTOCOL_SESSION_ID;
    }
}
