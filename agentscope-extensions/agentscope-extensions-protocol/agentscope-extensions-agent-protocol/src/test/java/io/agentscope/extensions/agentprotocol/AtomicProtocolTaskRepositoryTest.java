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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Source compatibility for repositories written against the published save/find interface. */
class AtomicProtocolTaskRepositoryTest {

    @Test
    @DisplayName("a save/find-only repository still compiles and works through the adapter")
    void legacyRepositoryRemainsUsable() {
        LegacyRepository legacy = new LegacyRepository(false);
        AtomicProtocolTaskRepository repository = AtomicProtocolTaskRepository.adapt(legacy);
        TaskRecord record =
                new TaskRecord("task-1", "worker", "parent", "parent-session", "conv-1");

        assertTrue(repository.create(record));
        assertFalse(
                repository.create(record),
                "the adapter must preserve create's insert-only contract");

        repository
                .update(
                        "task-1",
                        current -> {
                            current.setStatus(TaskStatus.RUNNING);
                            return Optional.of(current);
                        })
                .orElseThrow();

        assertEquals(TaskStatus.RUNNING, legacy.find("task-1").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("a distributed save/find-only repository is rejected instead of lock-wrapped")
    void distributedLegacyRepositoryIsRejected() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AtomicProtocolTaskRepository.adapt(new LegacyRepository(true)));

        assertTrue(error.getMessage().contains("does not implement"));
    }

    /** The complete published repository surface: save and find. */
    private static final class LegacyRepository implements ProtocolTaskRepository {

        private final Map<String, TaskRecord> records = new ConcurrentHashMap<>();
        private final boolean distributed;

        private LegacyRepository(boolean distributed) {
            this.distributed = distributed;
        }

        @Override
        public void save(TaskRecord record) {
            records.put(record.getTaskId(), record);
        }

        @Override
        public Optional<TaskRecord> find(String taskId) {
            return Optional.ofNullable(records.get(taskId));
        }

        @Override
        public boolean isDistributed() {
            return distributed;
        }
    }
}
