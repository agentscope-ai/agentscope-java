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
package io.agentscope.extensions.agentprotocol;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** Process-local atomic adapter for a legacy {@link ProtocolTaskRepository}. */
final class SerializedProtocolTaskRepository implements AtomicProtocolTaskRepository {

    private static final int LOCK_STRIPE_COUNT = 64;
    private static final ReentrantLock[] LOCKS = createLocks();

    private final ProtocolTaskRepository delegate;

    SerializedProtocolTaskRepository(ProtocolTaskRepository delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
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
            if (delegate.find(taskId).isPresent()) {
                return false;
            }
            delegate.save(record);
            return true;
        } finally {
            lock.unlock();
        }
    }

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
            Optional<TaskRecord> stored = delegate.find(taskId);
            if (stored.isEmpty()) {
                return Optional.empty();
            }
            Optional<TaskRecord> next = Objects.requireNonNull(step.apply(stored.get()), "step");
            if (next.isPresent()) {
                delegate.save(next.get());
            }
            return next.isEmpty() ? stored : next;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void save(TaskRecord record) {
        delegate.save(record);
    }

    @Override
    public Optional<TaskRecord> find(String taskId) {
        return delegate.find(taskId);
    }

    @Override
    public List<TaskRecord> list(Set<TaskStatus> statuses, int limit, int offset) {
        return delegate.list(statuses, limit, offset);
    }

    @Override
    public void delete(String taskId) {
        delegate.delete(taskId);
    }

    @Override
    public boolean isDistributed() {
        return delegate.isDistributed();
    }

    private static ReentrantLock lockFor(String taskId) {
        return LOCKS[Math.floorMod(taskId.hashCode(), LOCKS.length)];
    }

    private static ReentrantLock[] createLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPE_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }
}
