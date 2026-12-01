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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** CAS-backed task records, including the terminal-state race that motivated the repository. */
class BaseStoreProtocolTaskRepositoryTest {

    private final InMemoryStore store = new InMemoryStore();
    private final BaseStoreProtocolTaskRepository repository =
            new BaseStoreProtocolTaskRepository(store);

    @Test
    void createsAndReadsARecordThroughTheSharedStore() {
        TaskRecord record = record("t1");
        assertTrue(repository.create(record), "a free id must be inserted");

        TaskRecord created =
                repository
                        .update(
                                "t1",
                                current -> {
                                    current.setStatus(TaskStatus.RUNNING);
                                    return Optional.of(current);
                                })
                        .orElseThrow();

        assertEquals(TaskStatus.RUNNING, created.getStatus());
        TaskRecord seen = repository.find("t1").orElseThrow();
        assertEquals("conv-1", seen.getSubSessionId());
        assertEquals(TaskStatus.RUNNING, seen.getStatus());
    }

    @Test
    @Timeout(10)
    void concurrentTerminalTransitionsDoNotOverwriteEachOther() throws Exception {
        TaskRecord running = record("t1");
        running.setStatus(TaskStatus.RUNNING);
        repository.save(running);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            workers.submit(() -> transition(start, TaskStatus.COMPLETED, "done"));
            workers.submit(() -> transition(start, TaskStatus.CANCELLED, null));
            start.countDown();
            workers.shutdown();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }

        TaskRecord settled = repository.find("t1").orElseThrow();
        assertTrue(settled.getStatus().isTerminal());
        if (settled.getStatus() == TaskStatus.COMPLETED) {
            assertEquals("done", settled.getResult());
        } else {
            assertEquals(TaskStatus.CANCELLED, settled.getStatus());
        }
    }

    private void transition(CountDownLatch start, TaskStatus status, String result) {
        try {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            repository
                    .update(
                            "t1",
                            current -> {
                                if (current.getStatus().isTerminal()) {
                                    return Optional.empty();
                                }
                                current.setStatus(status);
                                current.setResult(result);
                                current.touch();
                                return Optional.of(current);
                            })
                    .orElseThrow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void listsByStatusAndPaginatesAcrossPages() {
        TaskRecord completed = record("t-a");
        completed.setStatus(TaskStatus.COMPLETED);
        repository.save(completed);
        for (int i = 0; i < 3; i++) {
            TaskRecord running = record("t-r" + i);
            running.setStatus(TaskStatus.RUNNING);
            repository.save(running);
        }

        List<TaskRecord> runningOnly = repository.list(Set.of(TaskStatus.RUNNING), 10, 0);
        assertEquals(3, runningOnly.size(), "the status filter must be applied before paging");
        assertTrue(
                runningOnly.stream().allMatch(r -> r.getStatus() == TaskStatus.RUNNING),
                "a filtered sweep must not leak other statuses");

        List<TaskRecord> firstPage = repository.list(Set.of(), 2, 0);
        List<TaskRecord> secondPage = repository.list(Set.of(), 2, 2);
        assertEquals(2, firstPage.size());
        assertEquals(2, secondPage.size());
        Set<String> seen = new HashSet<>();
        firstPage.forEach(r -> seen.add(r.getTaskId()));
        secondPage.forEach(r -> seen.add(r.getTaskId()));
        assertEquals(4, seen.size(), "pages must not overlap: " + seen);
    }

    private static TaskRecord record(String taskId) {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        assertNotNull(record.getCreatedAt());
        return record;
    }
}
