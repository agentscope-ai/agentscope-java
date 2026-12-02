/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ExecutionThreadsTest {
    @Test
    void zeroRunsTasksConcurrentlyAndUsesVirtualThreadsWhenAvailable() throws Exception {
        var threads = ExecutionThreads.create(0, "test-elastic");
        var started = new CountDownLatch(40);
        var release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 40; i++) {
                threads.submit(
                        () -> {
                            started.countDown();
                            release.await();
                            return null;
                        });
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            if (Runtime.version().feature() >= 21) {
                var virtual =
                        threads.submit(
                                () ->
                                        Thread.class
                                                .getMethod("isVirtual")
                                                .invoke(Thread.currentThread()));
                assertEquals(true, virtual.get(5, TimeUnit.SECONDS));
            }
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void aPositiveLimitStillQueuesExcessWork() throws Exception {
        var threads = ExecutionThreads.create(1, "test-limited");
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            threads.submit(
                    () -> {
                        running.countDown();
                        release.await();
                        return null;
                    });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            var queued = threads.submit(() -> "second");
            assertFalse(queued.isDone());
            release.countDown();
            assertEquals("second", queued.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }
}
