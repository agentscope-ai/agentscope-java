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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract every {@link AtomicProtocolTaskRepository} must satisfy.
 *
 * <p>This is the specification the state machine relies on, written as tests so an implementation
 * cannot be "almost right". A custom repository extends this class and supplies one method:
 *
 * <pre>{@code
 * class MyRepositoryContractTest extends ProtocolTaskRepositoryContract {
 *     @Override
 *     protected AtomicProtocolTaskRepository newRepository() {
 *         return new MyRepository(dataSource);
 *     }
 * }
 * }</pre>
 *
 * <p>Two rules are easy to get wrong and are pinned first: {@link AtomicProtocolTaskRepository#create}
 * must not overwrite an existing record (submission decides the winner through it), and {@link
 * AtomicProtocolTaskRepository#update} must re-read after a lost race instead of writing what it read
 * before.
 */
abstract class ProtocolTaskRepositoryContract {

    /**
     * A repository backed by a fresh, empty space.
     *
     * <p>Called before each test, so an implementation may hand out a new instance or clear its
     * storage; the tests assume they start from nothing.
     */
    protected abstract AtomicProtocolTaskRepository newRepository();

    @Test
    void createInsertsAnAbsentRecordAndReportsTrue() {
        AtomicProtocolTaskRepository repository = newRepository();

        assertTrue(repository.create(record("t1", TaskStatus.PENDING)));
        assertEquals(TaskStatus.PENDING, repository.find("t1").orElseThrow().getStatus());
    }

    @Test
    void createRefusesToOverwriteAnExistingRecord() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.PENDING));

        assertFalse(
                repository.create(record("t1", TaskStatus.RUNNING)),
                "two submissions of one id must not both believe they created it");
        assertEquals(
                TaskStatus.PENDING,
                repository.find("t1").orElseThrow().getStatus(),
                "the stored record must be left exactly as it was");
    }

    @Test
    void updateReportsAbsenceInsteadOfCreating() {
        AtomicProtocolTaskRepository repository = newRepository();

        Optional<TaskRecord> stored = repository.update("missing", current -> Optional.of(current));

        assertTrue(stored.isEmpty(), "update must never create a record; that is create's job");
        assertTrue(repository.find("missing").isEmpty());
    }

    @Test
    void updateWritesWhatTheStepReturns() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.PENDING));

        Optional<TaskRecord> stored =
                repository.update(
                        "t1",
                        current -> {
                            current.setStatus(TaskStatus.RUNNING);
                            return Optional.of(current);
                        });

        assertEquals(TaskStatus.RUNNING, stored.orElseThrow().getStatus());
        assertEquals(TaskStatus.RUNNING, repository.find("t1").orElseThrow().getStatus());
    }

    @Test
    void updateWritesNothingWhenTheStepDeclines() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.COMPLETED));

        Optional<TaskRecord> stored = repository.update("t1", current -> Optional.empty());

        assertEquals(
                TaskStatus.COMPLETED,
                stored.orElseThrow().getStatus(),
                "a declined transition must return the record that is still stored");
        assertEquals(TaskStatus.COMPLETED, repository.find("t1").orElseThrow().getStatus());
    }

    @Test
    void findReturnsEmptyForAnUnknownOrBlankId() {
        AtomicProtocolTaskRepository repository = newRepository();

        assertTrue(repository.find("unknown").isEmpty());
        assertTrue(repository.find(null).isEmpty());
        assertTrue(repository.find("  ").isEmpty());
    }

    @Test
    void deleteIsIdempotent() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.COMPLETED));

        repository.delete("t1");
        assertTrue(repository.find("t1").isEmpty());

        repository.delete("t1");
        repository.delete(null);
    }

    @Test
    void saveReplacesTheWholeRecord() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.PENDING));

        repository.save(record("t1", TaskStatus.CANCELLED));

        assertEquals(TaskStatus.CANCELLED, repository.find("t1").orElseThrow().getStatus());
    }

    @Test
    void listFiltersByStatusAndHonoursTheLimit() {
        AtomicProtocolTaskRepository repository = newRepository();
        repository.create(record("t1", TaskStatus.RUNNING));
        repository.create(record("t2", TaskStatus.RUNNING));
        repository.create(record("t3", TaskStatus.COMPLETED));

        List<TaskRecord> running = repository.list(Set.of(TaskStatus.RUNNING), 10, 0);
        List<TaskRecord> limited = repository.list(Set.of(), 2, 0);

        assertEquals(2, running.size(), "only the running records match");
        assertTrue(
                running.stream().allMatch(r -> r.getStatus() == TaskStatus.RUNNING),
                "a status filter must not leak other statuses");
        assertEquals(2, limited.size(), "the limit caps the page even without a filter");
    }

    /** A record with the minimum fields these tests need. */
    protected static TaskRecord record(String taskId, TaskStatus status) {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        record.setStatus(status);
        return record;
    }
}
