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

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The atomicity guarantee has to live in the repository, not in a caller-side lock.
 *
 * <p>Two repository instances are used deliberately: a lock held as an instance field would let
 * them interleave, which is the situation a second {@code AgentProtocolTaskStore} in the same JVM
 * creates. Each writer increments a counter stored in the record, so any lost read-modify-write
 * shows up as a final value below the number of writers.
 *
 * <p>The writer count is eight, which is above what one task sees in practice (the run thread, a
 * {@code /cancel}, a read-side repair and a {@code /resume} are the only writers). Raising it much
 * further measures the compare-and-set retry budget rather than the contract: a lock-free store can
 * legitimately exhaust its retries under thirty simultaneous writers, and it reports that as an
 * exception instead of losing a transition.
 */
class ProtocolTaskRepositoryConcurrencyTest {

    private static final int WRITERS = 8;
    private static final int ROUNDS = 50;

    @TempDir Path tempDir;

    @Test
    @Timeout(60)
    void twoWorkspaceRepositoriesOverOneDirectoryDoNotLoseUpdates() throws Exception {
        WorkspaceProtocolTaskRepository first = new WorkspaceProtocolTaskRepository(tempDir);
        WorkspaceProtocolTaskRepository second = new WorkspaceProtocolTaskRepository(tempDir);

        assertNoLostUpdates("t-workspace", first, second);
    }

    @Test
    @Timeout(60)
    void twoBaseStoreRepositoriesOverOneStoreDoNotLoseUpdates() throws Exception {
        InMemoryStore store = new InMemoryStore();
        BaseStoreProtocolTaskRepository first = new BaseStoreProtocolTaskRepository(store);
        BaseStoreProtocolTaskRepository second = new BaseStoreProtocolTaskRepository(store);

        assertNoLostUpdates("t-basestore", first, second);
    }

    private void assertNoLostUpdates(
            String taskId, AtomicProtocolTaskRepository first, AtomicProtocolTaskRepository second)
            throws Exception {
        TaskRecord record = new TaskRecord(taskId, "worker", "parent", "parent-session", "conv-1");
        record.setStatus(TaskStatus.RUNNING);
        record.setResult("0");
        first.save(record);

        List<AtomicProtocolTaskRepository> writers = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
            writers.add(i % 2 == 0 ? first : second);
        }

        ExecutorService pool = Executors.newFixedThreadPool(WRITERS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (AtomicProtocolTaskRepository writer : writers) {
                futures.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    for (int round = 0; round < ROUNDS; round++) {
                                        writer.update(
                                                        taskId,
                                                        current -> {
                                                            int seen =
                                                                    Integer.parseInt(
                                                                            current.getResult());
                                                            current.setResult(
                                                                    String.valueOf(seen + 1));
                                                            return Optional.of(current);
                                                        })
                                                .orElseThrow();
                                    }
                                    return null;
                                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(50, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(
                String.valueOf(WRITERS * ROUNDS),
                first.find(taskId).orElseThrow().getResult(),
                "every increment must be visible: a lower value means an update was overwritten");
    }
}
