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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * {@link ProtocolTaskRepository} backed by a dedicated {@link WorkspaceManager} writing into the
 * synthetic {@link AgentProtocolConstants#PROTOCOL_AGENT_ID} /
 * {@link AgentProtocolConstants#PROTOCOL_SESSION_ID} bucket.
 *
 * <p>Pass a manager rooted at the protocol control-plane path (not an execution agent's
 * workspace) so multi-agent deployments keep task metadata separate from each agent's files.
 */
public final class WorkspaceProtocolTaskRepository implements AtomicProtocolTaskRepository {

    private static final int LOCK_STRIPE_COUNT = 64;

    private static final ReentrantLock[] TASK_LOCKS = taskLocks();

    private final WorkspaceManager workspaceManager;

    public WorkspaceProtocolTaskRepository(WorkspaceManager workspaceManager) {
        this.workspaceManager = Objects.requireNonNull(workspaceManager, "workspaceManager");
    }

    /** Creates a repository rooted at {@code taskStorePath} with a fresh local workspace manager. */
    public WorkspaceProtocolTaskRepository(Path taskStorePath) {
        this(new WorkspaceManager(Objects.requireNonNull(taskStorePath, "taskStorePath")));
    }

    /** Returns the underlying workspace manager (control-plane root only). */
    public WorkspaceManager workspaceManager() {
        return workspaceManager;
    }

    @Override
    public void save(TaskRecord record) {
        Objects.requireNonNull(record, "record");
        persist(record);
    }

    /** Writes one whole record and reports whether the file layer accepted it. */
    private boolean persist(TaskRecord record) {
        return workspaceManager.writeTaskRecord(
                RuntimeContext.empty(),
                AgentProtocolConstants.PROTOCOL_AGENT_ID,
                AgentProtocolConstants.PROTOCOL_SESSION_ID,
                record);
    }

    @Override
    public Optional<TaskRecord> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return workspaceManager.readTaskRecord(
                RuntimeContext.empty(),
                AgentProtocolConstants.PROTOCOL_AGENT_ID,
                AgentProtocolConstants.PROTOCOL_SESSION_ID,
                taskId);
    }

    @Override
    public void delete(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        workspaceManager.deleteTaskRecord(
                RuntimeContext.empty(),
                AgentProtocolConstants.PROTOCOL_AGENT_ID,
                AgentProtocolConstants.PROTOCOL_SESSION_ID,
                taskId);
    }

    @Override
    public boolean create(TaskRecord record) {
        Objects.requireNonNull(record, "record");
        String taskId = record.getTaskId();
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        ReentrantLock lock = lockFor(taskId);
        lock.lock();
        try {
            if (find(taskId).isPresent()) {
                return false;
            }
            return persist(record);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Applies an atomic transition with a JVM-wide striped lock.
     *
     * <p>The lock table is {@code static}: the same task id maps to the same monitor in every
     * repository instance of this JVM, so two {@code AgentProtocolTaskStore} instances sharing one
     * workspace still serialize their transitions. Cross-process atomicity is out of scope — this is
     * the single-instance default, and {@link #isDistributed()} stays {@code false}.
     */
    @Override
    public Optional<TaskRecord> update(
            String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        Objects.requireNonNull(step, "step");
        ReentrantLock lock = lockFor(taskId);
        lock.lock();
        try {
            Optional<TaskRecord> stored = find(taskId);
            if (stored.isEmpty()) {
                return Optional.empty();
            }
            Optional<TaskRecord> next = Objects.requireNonNull(step.apply(stored.get()), "step");
            if (next.isEmpty()) {
                // The step declined the transition; report the record that is still stored.
                return stored;
            }
            if (!persist(next.get())) {
                // The file layer keeps a terminal status and a recorded cancellation, so it can
                // refuse a write the step thought was fine. Report what is stored, not what was
                // intended: the caller decides what happened from the record it gets back.
                return find(taskId);
            }
            return next;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lists records from the control-plane bucket, newest first.
     *
     * <p>Enumerating is what lets the read-side repair converge: it only settles a record someone
     * reads. An operator sweep also uses it, so its cost is one read of the task file — acceptable
     * for an operator action, never on a request path.
     */
    @Override
    public List<TaskRecord> list(Set<TaskStatus> statuses, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        Set<TaskStatus> wanted = statuses == null ? Set.of() : statuses;
        List<TaskRecord> matching = new ArrayList<>();
        for (TaskRecord record :
                workspaceManager.listTaskRecords(
                        RuntimeContext.empty(),
                        AgentProtocolConstants.PROTOCOL_AGENT_ID,
                        AgentProtocolConstants.PROTOCOL_SESSION_ID)) {
            if (wanted.isEmpty() || wanted.contains(record.getStatus())) {
                matching.add(record);
            }
        }
        Comparator<Instant> newestFirst = Comparator.nullsLast(Comparator.reverseOrder());
        matching.sort(
                Comparator.comparing(
                        (TaskRecord taskRecord) ->
                                taskRecord.getLastUpdatedAt() != null
                                        ? taskRecord.getLastUpdatedAt()
                                        : taskRecord.getCreatedAt(),
                        newestFirst));
        int from = Math.min(offset, matching.size());
        int to = Math.min(from + limit, matching.size());
        return new ArrayList<>(matching.subList(from, to));
    }

    private static ReentrantLock lockFor(String taskId) {
        return TASK_LOCKS[Math.floorMod(taskId.hashCode(), TASK_LOCKS.length)];
    }

    private static ReentrantLock[] taskLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPE_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }
}
