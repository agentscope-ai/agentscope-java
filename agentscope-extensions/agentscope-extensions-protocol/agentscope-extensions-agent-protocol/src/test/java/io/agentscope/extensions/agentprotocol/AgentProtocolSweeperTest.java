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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The optional convergence timer: what it settles, and that it stays off unless configured.
 *
 * <p>The orphan is staged by shortening the lease TTL rather than by back-dating the record, because
 * writing through the repository refreshes the timestamp — the store floors the TTL at one second, so
 * the test waits just past that floor.
 */
@Timeout(30)
class AgentProtocolSweeperTest {

    @TempDir Path tempDir;

    private WorkspaceProtocolTaskRepository repository;

    @BeforeEach
    void setUp() {
        repository = new WorkspaceProtocolTaskRepository(tempDir);
    }

    @Test
    void aSweepSettlesRecordsNoClientEverReads() throws Exception {
        AgentProtocolTaskStore store = storeWithLeaseTtl(1_000L);
        try {
            seed("t-1", TaskStatus.RUNNING);
            Thread.sleep(1_200);

            assertEquals(1, store.sweep(10), "one open record must be converged");

            TaskRecord stored = repository.find("t-1").orElseThrow();
            assertEquals(TaskStatus.FAILED, stored.getStatus());
            assertTrue(
                    String.valueOf(stored.getErrorMessage()).contains("owner_lost"),
                    "the failure must name the reason, got " + stored.getErrorMessage());
        } finally {
            store.close();
        }
    }

    @Test
    void anOpenRecordInsideTheLeaseWindowSurvivesASweep() {
        AgentProtocolTaskStore store = storeWithLeaseTtl(60_000L);
        try {
            seed("t-2", TaskStatus.RUNNING);

            assertEquals(0, store.sweep(10), "a record inside the TTL may still have a live run");
            assertEquals(TaskStatus.RUNNING, repository.find("t-2").orElseThrow().getStatus());
        } finally {
            store.close();
        }
    }

    @Test
    void theTimerIsOffByDefaultAndStartsOnlyWithAnInterval() {
        AgentProtocolProperties off = new AgentProtocolProperties();
        try (AgentProtocolSweeper sweeper = new AgentProtocolSweeper(store(off), off)) {
            assertFalse(sweeper.isEnabled(), "no interval means no thread");
        }

        AgentProtocolProperties on = new AgentProtocolProperties();
        on.setSweepIntervalMs(100L);
        try (AgentProtocolSweeper sweeper = new AgentProtocolSweeper(store(on), on)) {
            assertTrue(sweeper.isEnabled());
        }
    }

    @Test
    void theTimerSettlesWithoutAnyRead() throws Exception {
        AgentProtocolProperties properties = new AgentProtocolProperties();
        properties.setRunLeaseTtlMs(1_000L);
        properties.setSweepIntervalMs(100L);
        AgentProtocolTaskStore store = store(properties);
        try (AgentProtocolSweeper sweeper = new AgentProtocolSweeper(store, properties)) {
            seed("t-4", TaskStatus.RUNNING);
            Thread.sleep(1_200);

            Optional<TaskRecord> settled = awaitTerminal("t-4", 5_000L);
            assertTrue(settled.isPresent(), "the timer must converge without a reader");
            assertEquals(TaskStatus.FAILED, settled.get().getStatus());

            // The counters are what a health check reads; a silent timer is indistinguishable
            // from a broken one without them.
            assertEquals(0, sweeper.consecutiveFailures());
            assertNotNull(sweeper.lastSuccessAt(), "a completed tick must record its time");
            assertTrue(
                    sweeper.totalSettled() >= 1,
                    "the settled count must survive later empty ticks");
        } finally {
            store.close();
        }
    }

    /**
     * A repository that cannot enumerate is a permanent condition, not a transient one. The timer
     * has to keep ticking anyway: stopping would hide a later fix to the repository, and the warning
     * is emitted once rather than every interval.
     */
    @Test
    void aRepositoryThatCannotEnumerateKeepsTheScheduleAlive() throws Exception {
        CountingRepository deaf =
                new CountingRepository(new UnsupportedOperationException("cannot enumerate"));
        AgentProtocolProperties properties = new AgentProtocolProperties();
        properties.setSweepIntervalMs(20L);
        AgentProtocolTaskStore store =
                new AgentProtocolTaskStore(
                        request -> null, deaf, new AgentProtocolTaskEventBus(), properties);
        try (AgentProtocolSweeper sweeper = new AgentProtocolSweeper(store, properties)) {
            Thread.sleep(150);
        } finally {
            store.close();
        }

        assertTrue(
                deaf.calls.get() >= 2,
                "a rejected tick must not cancel the schedule, ticks=" + deaf.calls.get());
    }

    /** One failed tick — a shared registry being unreachable, say — must not stop the next one. */
    @Test
    void aFailedTickDoesNotCancelTheSchedule() throws Exception {
        CountingRepository broken =
                new CountingRepository(new IllegalStateException("store unavailable"));
        AgentProtocolProperties properties = new AgentProtocolProperties();
        properties.setSweepIntervalMs(20L);
        AgentProtocolTaskStore store =
                new AgentProtocolTaskStore(
                        request -> null, broken, new AgentProtocolTaskEventBus(), properties);
        AgentProtocolSweeper sweeper = new AgentProtocolSweeper(store, properties);
        try {
            Thread.sleep(150);
            assertTrue(
                    sweeper.consecutiveFailures() >= 1,
                    "a failing tick must be visible to a health check");
        } finally {
            sweeper.close();
            store.close();
        }

        assertTrue(
                broken.calls.get() >= 2,
                "the next tick must still run, ticks=" + broken.calls.get());
    }

    /** Counts enumeration attempts and fails every one of them. */
    private static final class CountingRepository implements ProtocolTaskRepository {

        private final RuntimeException failure;
        private final AtomicInteger calls = new AtomicInteger();

        CountingRepository(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public void save(TaskRecord record) {}

        @Override
        public Optional<TaskRecord> find(String taskId) {
            return Optional.empty();
        }

        @Override
        public List<TaskRecord> list(Set<TaskStatus> statuses, int limit, int offset) {
            calls.incrementAndGet();
            throw failure;
        }
    }

    private Optional<TaskRecord> awaitTerminal(String taskId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Optional<TaskRecord> found = repository.find(taskId);
            if (found.isPresent() && found.get().getStatus().isTerminal()) {
                return found;
            }
            Thread.sleep(50);
        }
        return repository.find(taskId).filter(record -> record.getStatus().isTerminal());
    }

    private AgentProtocolTaskStore storeWithLeaseTtl(long leaseTtlMs) {
        AgentProtocolProperties properties = new AgentProtocolProperties();
        properties.setRunLeaseTtlMs(leaseTtlMs);
        return store(properties);
    }

    private AgentProtocolTaskStore store(AgentProtocolProperties properties) {
        return new AgentProtocolTaskStore(
                request -> null, repository, new AgentProtocolTaskEventBus(), properties);
    }

    /** Stages a record whose run is gone: written straight to the repository, no lease taken. */
    private void seed(String taskId, TaskStatus status) {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        record.setStatus(status);
        repository.save(record);
    }
}
