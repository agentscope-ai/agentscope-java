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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The archival entry points: the framework never expires anything on its own, so a deployment that
 * wants bounded retention deletes through these methods.
 *
 * <p>Each case also pins the semantic a caller has to accept: deleting a session record releases the
 * id for a different owner, while dropping only the pointer leaves ownership intact.
 */
class ArchivalDeleteTest {

    private static final Duration TTL = Duration.ofSeconds(30);

    @TempDir Path tempDir;

    @Test
    void workspaceRepositoryDeletesARecord() {
        WorkspaceProtocolTaskRepository repository = new WorkspaceProtocolTaskRepository(tempDir);
        repository.save(record("t-1"));

        repository.delete("t-1");

        assertTrue(repository.find("t-1").isEmpty(), "the record must be gone");
        repository.delete("t-1"); // idempotent: an absent record is not an error
    }

    @Test
    void baseStoreRepositoryDeletesARecord() {
        BaseStoreProtocolTaskRepository repository =
                new BaseStoreProtocolTaskRepository(new InMemoryStore());
        repository.save(record("t-1"));

        repository.delete("t-1");

        assertTrue(repository.find("t-1").isEmpty(), "the record must be gone");
        repository.delete("t-1");
    }

    @Test
    void sessionRegistryClearsThePointerButKeepsOwnership() {
        BaseStoreProtocolSessionRegistry registry = registry();
        registry.registerOrVerify("s-1", "u1", "worker", "planner");
        registry.bindCurrentTurn("s-1", "t-1");

        registry.clearCurrentTurn("s-1");

        assertTrue(registry.currentTurn("s-1").isEmpty(), "the pointer must be gone");
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.registerOrVerify("s-1", "u2", "worker", "planner"),
                "ownership must survive: the id still belongs to u1");
    }

    @Test
    void sessionRegistryDeleteReleasesTheId() {
        BaseStoreProtocolSessionRegistry registry = registry();
        registry.registerOrVerify("s-1", "u1", "worker", "planner");
        registry.bindCurrentTurn("s-1", "t-1");

        registry.delete("s-1");

        assertTrue(registry.currentTurn("s-1").isEmpty());
        // After archival the id has no owner, so a different user registers it as new.
        registry.registerOrVerify("s-1", "u2", "worker", "planner");
    }

    @Test
    void inMemoryRunRegistryDeletesALease() {
        InMemoryProtocolTaskRunRegistry registry = InMemoryProtocolTaskRunRegistry.inMemory();
        registry.tryAcquire("t-1", TTL).orElseThrow();

        registry.delete("t-1");

        assertTrue(registry.find("t-1").isEmpty(), "the lease must be gone");
        assertTrue(
                registry.tryAcquire("t-1", TTL).isPresent(),
                "a deleted lease frees the task for the next acquisition");
    }

    private BaseStoreProtocolSessionRegistry registry() {
        return new BaseStoreProtocolSessionRegistry(new InMemoryStore());
    }

    /**
     * Deleting is opt-in. An implementation that does not support it must fail loudly, not accept a
     * call and silently keep the record — a caller archiving data has to know it did not happen.
     */
    @Test
    void anImplementationWithoutDeletionRefusesInsteadOfPretending() {
        ProtocolTaskRepository repository = mock(ProtocolTaskRepository.class, CALLS_REAL_METHODS);
        ProtocolSessionRegistry sessions = mock(ProtocolSessionRegistry.class, CALLS_REAL_METHODS);

        assertThrows(UnsupportedOperationException.class, () -> repository.delete("t-1"));
        assertThrows(UnsupportedOperationException.class, () -> sessions.delete("conv-1"));
    }

    private static TaskRecord record(String taskId) {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        record.setStatus(TaskStatus.COMPLETED);
        return record;
    }
}
