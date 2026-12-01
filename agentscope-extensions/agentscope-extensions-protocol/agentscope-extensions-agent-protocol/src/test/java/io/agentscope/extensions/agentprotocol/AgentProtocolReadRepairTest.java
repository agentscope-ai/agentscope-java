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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * The read-side repair, exercised directly rather than through a cluster scenario.
 *
 * <p>A record left {@code running} by a dead instance has no live lease. The next reader settles it
 * as {@code owner_lost} instead of letting a client wait on a run that no longer exists. The two
 * negative cases pin the boundaries: a record inside the lease window is still considered alive, and
 * a terminal record is never rewritten.
 *
 * <p>The orphan is staged by back-dating the record in a repository that preserves timestamps, so the
 * test is independent of wall-clock sleeps.
 */
class AgentProtocolReadRepairTest {

    private final ProtocolTaskRepository repository = new MapRepository();

    @Test
    void aRunningRecordNobodyHoldsIsSettledAsOwnerLost() throws Exception {
        AgentProtocolTaskStore store = storeWithLeaseTtl(1_000L);
        seed("t-1", TaskStatus.RUNNING, Instant.now().minusSeconds(2));

        store.snapshot("t-1");

        TaskRecord stored = repository.find("t-1").orElseThrow();
        assertEquals(TaskStatus.FAILED, stored.getStatus(), "the orphan must be settled");
        assertTrue(
                String.valueOf(stored.getErrorMessage()).contains("owner_lost"),
                "the failure must name the reason, got " + stored.getErrorMessage());
    }

    @Test
    void aRunningRecordInsideTheLeaseWindowIsLeftAlone() {
        AgentProtocolTaskStore store = storeWithLeaseTtl(60_000L);
        seed("t-2", TaskStatus.RUNNING, Instant.now());

        store.snapshot("t-2");

        assertEquals(
                TaskStatus.RUNNING,
                repository.find("t-2").orElseThrow().getStatus(),
                "a record inside the lease TTL may still be alive");
    }

    @Test
    void aTerminalRecordIsNeverRewritten() {
        AgentProtocolTaskStore store = storeWithLeaseTtl(1_000L);
        seed("t-3", TaskStatus.COMPLETED, Instant.now().minusSeconds(2));

        store.snapshot("t-3");

        assertEquals(
                TaskStatus.COMPLETED,
                repository.find("t-3").orElseThrow().getStatus(),
                "a finished task must keep its result");
    }

    private AgentProtocolTaskStore storeWithLeaseTtl(long leaseTtlMs) {
        AgentProtocolProperties properties = new AgentProtocolProperties();
        properties.setRunLeaseTtlMs(leaseTtlMs);
        return new AgentProtocolTaskStore(
                request -> null, repository, new AgentProtocolTaskEventBus(), properties);
    }

    /** Stages a record whose run is gone: written straight to the repository, no lease taken. */
    private void seed(String taskId, TaskStatus status, Instant lastUpdatedAt) {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        record.setStatus(status);
        record.setLastUpdatedAt(lastUpdatedAt);
        repository.save(record);
    }

    /** Preserves the exact timestamp written by the test. */
    private static final class MapRepository implements ProtocolTaskRepository {

        private final ConcurrentHashMap<String, TaskRecord> records = new ConcurrentHashMap<>();

        @Override
        public void save(TaskRecord record) {
            records.put(record.getTaskId(), record);
        }

        @Override
        public Optional<TaskRecord> find(String taskId) {
            return Optional.ofNullable(records.get(taskId));
        }
    }
}
