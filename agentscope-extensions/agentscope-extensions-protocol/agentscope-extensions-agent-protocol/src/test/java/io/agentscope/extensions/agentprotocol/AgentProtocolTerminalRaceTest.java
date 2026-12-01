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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A submission that lost the race to {@code /cancel} must not produce work.
 *
 * <p>Two windows exist between the terminal check in {@code submit} and the first write the run
 * makes: {@code /cancel} can settle the record before {@code updateRunning} lands, and
 * {@code createTask} can overwrite a record that was settled after the second check. Both are
 * covered here — the first through a parked repository write, the second by calling the store's
 * creation step directly.
 */
class AgentProtocolTerminalRaceTest {

    @TempDir Path tempDir;

    @Test
    @Timeout(20)
    void aRunCancelledBeforeItsRunningWriteDoesNotReachTheAgent() throws Exception {
        CountDownLatch runningWriteReached = new CountDownLatch(1);
        CountDownLatch releaseRunningWrite = new CountDownLatch(1);
        CountDownLatch runningWriteReturned = new CountDownLatch(1);
        CountDownLatch agentCreated = new CountDownLatch(1);
        AtomicInteger updates = new AtomicInteger();

        WorkspaceProtocolTaskRepository delegate = new WorkspaceProtocolTaskRepository(tempDir);
        ProtocolTaskRepository repository =
                new AtomicProtocolTaskRepository() {
                    @Override
                    public void save(TaskRecord record) {
                        delegate.save(record);
                    }

                    @Override
                    public Optional<TaskRecord> find(String taskId) {
                        return delegate.find(taskId);
                    }

                    @Override
                    public boolean create(TaskRecord record) {
                        // Call 1 is the insert inside createTask.
                        updates.incrementAndGet();
                        return delegate.create(record);
                    }

                    @Override
                    public Optional<TaskRecord> update(
                            String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
                        // Call 2 is updateRunning.
                        int call = updates.incrementAndGet();
                        if (call == 2) {
                            runningWriteReached.countDown();
                            boolean released = false;
                            while (!released) {
                                try {
                                    releaseRunningWrite.await();
                                    released = true;
                                } catch (InterruptedException e) {
                                    // /cancel interrupts the run thread through the bound handler.
                                    // Keep waiting: the test decides when the write may proceed, so
                                    // the cancel is guaranteed to land first.
                                }
                            }
                        }
                        try {
                            return delegate.update(taskId, step);
                        } finally {
                            if (call == 2) {
                                runningWriteReturned.countDown();
                            }
                        }
                    }
                };

        // Two registries over one store, with the second clocked past the first lease's TTL: the
        // takeover overwrites the lease record and therefore drops the cancel intent. Without the
        // updateRunning guard this is the window in which the run survives the cancel.
        InMemoryStore leaseStore = new InMemoryStore();
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        SharedTestRunRegistry ownerA =
                new SharedTestRunRegistry(
                        leaseStore, "owner-a", Clock.fixed(t0, ZoneOffset.UTC), true);
        SharedTestRunRegistry ownerB =
                new SharedTestRunRegistry(
                        leaseStore,
                        "owner-b",
                        Clock.fixed(t0.plusSeconds(120), ZoneOffset.UTC),
                        true);

        HarnessAgent agent = mock(HarnessAgent.class);
        AgentProtocolTaskStore store =
                new AgentProtocolTaskStore(
                        request -> {
                            agentCreated.countDown();
                            return agent;
                        },
                        repository,
                        new AgentProtocolTaskEventBus(),
                        new AgentProtocolProperties(),
                        List.of(),
                        ownerA,
                        BaseStoreProtocolTaskContextStore.inMemory());

        store.submit("race-terminal", "worker", "go", Map.of());
        assertTrue(
                runningWriteReached.await(5, TimeUnit.SECONDS),
                "run never reached its first write");

        store.cancel("race-terminal");
        assertEquals("cancelled", store.snapshot("race-terminal").get("status"));

        // A new owner takes the task over: this rewrites the lease without cancel_requested_at, so
        // the run's own cancel pre-check can no longer see the intent.
        assertTrue(
                ownerB.tryAcquire(
                                AgentProtocolTaskStore.taskLeaseKey("race-terminal"),
                                Duration.ofMinutes(1))
                        .isPresent(),
                "the second owner should take over the expired lease");

        releaseRunningWrite.countDown();
        assertTrue(runningWriteReturned.await(5, TimeUnit.SECONDS), "running write never returned");

        assertFalse(
                agentCreated.await(300, TimeUnit.MILLISECONDS),
                "the agent must not be created for a record that is already terminal");
        assertEquals("cancelled", store.snapshot("race-terminal").get("status"));
    }

    @Test
    void createTaskKeepsAnAlreadyTerminalRecord() {
        MapRepository repository = new MapRepository();
        TaskRecord cancelled =
                new TaskRecord("t-1", "worker", "parent", "parent-session", "conv-1");
        cancelled.setStatus(TaskStatus.CANCELLED);
        repository.records.put("t-1", cancelled);

        AgentProtocolTaskStore store =
                new AgentProtocolTaskStore(
                        request -> null,
                        repository,
                        new AgentProtocolTaskEventBus(),
                        new AgentProtocolProperties());

        TaskRecord pending = new TaskRecord("t-1", "worker", "parent", "parent-session", "conv-1");
        pending.setStatus(TaskStatus.PENDING);

        assertFalse(store.createTask(pending), "a terminal record must not be replaced");
        assertEquals(
                TaskStatus.CANCELLED,
                repository.records.get("t-1").getStatus(),
                "the terminal state must survive a late submission");
    }

    /** Minimal repository used to stage a record without a file system. */
    private static final class MapRepository implements AtomicProtocolTaskRepository {

        private final Map<String, TaskRecord> records = new ConcurrentHashMap<>();

        @Override
        public void save(TaskRecord record) {
            records.put(record.getTaskId(), record);
        }

        @Override
        public Optional<TaskRecord> find(String taskId) {
            return Optional.ofNullable(records.get(taskId));
        }

        @Override
        public boolean create(TaskRecord record) {
            return records.putIfAbsent(record.getTaskId(), record) == null;
        }

        @Override
        public Optional<TaskRecord> update(
                String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
            TaskRecord current = records.get(taskId);
            if (current == null) {
                return Optional.empty();
            }
            Optional<TaskRecord> next = step.apply(current);
            if (next.isEmpty()) {
                return Optional.of(current);
            }
            records.put(taskId, next.get());
            return next;
        }
    }
}
