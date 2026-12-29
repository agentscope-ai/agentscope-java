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
package io.agentscope.extensions.durable.rocketmq;

import io.agentscope.durable.DurableException;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** A send owns its upstream credit until its receipt commits. Retry only the failed storage write. */
final class PublicationReceipts implements AutoCloseable {
    private final ScheduledThreadPoolExecutor writer;
    private final long retryMillis;

    PublicationReceipts(String name, int parallelism, Duration retry) {
        retryMillis = retry.toMillis();
        writer =
                new ScheduledThreadPoolExecutor(
                        parallelism,
                        task -> {
                            var thread = new Thread(task, name);
                            thread.setDaemon(true);
                            return thread;
                        });
        writer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    void submit(Runnable write, Consumer<Throwable> completed, Consumer<Throwable> report) {
        Runnable attempt =
                new Runnable() {
                    public void run() {
                        try {
                            write.run();
                        } catch (RuntimeException failure) {
                            if (failure instanceof DurableException durable
                                    && durable.code() == DurableException.Code.UNAVAILABLE
                                    && !writer.isShutdown()) {
                                try {
                                    writer.schedule(this, retryMillis, TimeUnit.MILLISECONDS);
                                    report.accept(failure);
                                    return;
                                } catch (RejectedExecutionException stopped) {
                                    // Closing the host leaves any uncommitted receipt recoverable.
                                }
                            }
                            completed.accept(failure);
                            return;
                        }
                        completed.accept(null);
                    }
                };
        try {
            writer.execute(attempt);
        } catch (RejectedExecutionException stopped) {
            completed.accept(stopped);
        }
    }

    @Override
    public void close() {
        writer.shutdown();
    }
}
