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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * {@link ProtocolTaskRepository} keeping task records in one {@link BaseStore} namespace.
 *
 * <p>Writes use compare-and-set, so a completion, cancellation or pause written by another instance
 * cannot be overwritten by a stale read-modify-write cycle. The mapper mirrors the workspace task
 * record format and includes Java time support for {@link java.time.Instant} fields.
 */
public final class BaseStoreProtocolTaskRepository implements AtomicProtocolTaskRepository {

    private static final List<String> NAMESPACE = List.of("agent-protocol", "task-records");
    private static final int MAX_CAS_ATTEMPTS = 64;
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final BaseStore store;
    private final boolean distributed;

    /** Creates a repository; a non-memory store is treated as distributed shared state. */
    public BaseStoreProtocolTaskRepository(BaseStore store) {
        this(store, !(store instanceof InMemoryStore));
    }

    BaseStoreProtocolTaskRepository(BaseStore store, boolean distributed) {
        this.store = requireAtomic(store);
        this.distributed = distributed;
    }

    static BaseStoreProtocolTaskRepository shared(BaseStore store) {
        return new BaseStoreProtocolTaskRepository(store, true);
    }

    @Override
    public boolean isDistributed() {
        return distributed;
    }

    @Override
    public void save(TaskRecord record) {
        Objects.requireNonNull(record, "record");
        String taskId = Objects.requireNonNull(record.getTaskId(), "record.taskId");
        Map<String, Object> value = encode(record);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem current = store.get(NAMESPACE, taskId);
            long expectedVersion = current == null ? 0L : current.version();
            if (store.putIfVersion(NAMESPACE, taskId, value, expectedVersion)) {
                return;
            }
            pauseBeforeRetry(attempt);
        }
        throw conflict(taskId);
    }

    @Override
    public Optional<TaskRecord> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        StoreItem item = store.get(NAMESPACE, taskId);
        return item == null || item.value() == null
                ? Optional.empty()
                : Optional.of(decode(item.value()));
    }

    @Override
    public void delete(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        store.delete(NAMESPACE, taskId);
    }

    /**
     * Walks the record namespace page by page, filtering by status.
     *
     * <p>{@link BaseStore#search} cannot filter, so paging has to happen after the status test:
     * each page is scanned, matching records are counted towards {@code offset}/{@code limit}, and
     * the walk stops once enough are collected. That makes the cost proportional to the scanned
     * prefix rather than to the number of matches, which is acceptable for an operator sweep and
     * documented as such.
     */
    @Override
    public List<TaskRecord> list(Set<TaskStatus> statuses, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        Set<TaskStatus> wanted = statuses == null ? Set.of() : statuses;
        int page = Math.max(64, limit);
        int skipped = 0;
        int cursor = 0;
        List<TaskRecord> out = new ArrayList<>();
        while (out.size() < limit) {
            List<StoreItem> items = store.search(NAMESPACE, page, cursor);
            if (items == null || items.isEmpty()) {
                break;
            }
            for (StoreItem item : items) {
                if (item.value() == null) {
                    continue;
                }
                TaskRecord record = decode(item.value());
                if (!wanted.isEmpty() && !wanted.contains(record.getStatus())) {
                    continue;
                }
                if (skipped < offset) {
                    skipped++;
                    continue;
                }
                out.add(record);
                if (out.size() >= limit) {
                    break;
                }
            }
            cursor += items.size();
            if (items.size() < page) {
                break;
            }
        }
        return out;
    }

    @Override
    public boolean create(TaskRecord record) {
        Objects.requireNonNull(record, "record");
        String taskId = record.getTaskId();
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        // expectedVersion 0 is the store's create-if-absent: it fails when the key already exists,
        // so two submissions of one id cannot both be told they created it.
        return store.putIfVersion(NAMESPACE, taskId, encode(record), 0L);
    }

    @Override
    public Optional<TaskRecord> update(
            String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        Objects.requireNonNull(step, "step");
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            StoreItem current = store.get(NAMESPACE, taskId);
            TaskRecord before = current == null ? null : decode(current.value());
            if (before == null) {
                return Optional.empty();
            }
            Optional<TaskRecord> next = Objects.requireNonNull(step.apply(before), "step");
            if (next.isEmpty()) {
                // The step declined the transition, so no version is burned: report what is stored.
                return Optional.of(before);
            }
            if (store.putIfVersion(NAMESPACE, taskId, encode(next.get()), current.version())) {
                return next;
            }
            pauseBeforeRetry(attempt);
        }
        throw conflict(taskId);
    }

    /**
     * Spaces out compare-and-set retries.
     *
     * <p>Without a pause, writers of one record retry in lockstep and keep colliding, so the retry
     * budget can run out under a load the store could have served. The first attempts spin — a
     * conflict usually resolves in a few microseconds — and later ones park for a short random
     * interval so the writers fan out instead of racing in phase.
     */
    private static void pauseBeforeRetry(int attempt) {
        if (attempt < 4) {
            Thread.onSpinWait();
            return;
        }
        LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(100_000L, 1_000_000L));
    }

    private static BaseStore requireAtomic(BaseStore store) {
        Objects.requireNonNull(store, "store");
        if (!store.supportsAtomicJournalStorage()) {
            throw new IllegalStateException(
                    "BaseStoreProtocolTaskRepository requires atomic compare-and-set; "
                            + store.getClass().getName()
                            + " cannot fence concurrent task transitions");
        }
        return store;
    }

    private static Map<String, Object> encode(TaskRecord record) {
        @SuppressWarnings("unchecked")
        Map<String, Object> value = JSON.convertValue(record, Map.class);
        return value;
    }

    private static TaskRecord decode(Map<String, Object> value) {
        return JSON.convertValue(value, TaskRecord.class);
    }

    private static IllegalStateException conflict(String taskId) {
        return new IllegalStateException(
                "task record changed repeatedly while updating; retry task " + taskId);
    }
}
