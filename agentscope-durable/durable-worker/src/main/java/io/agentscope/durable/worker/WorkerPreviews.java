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

package io.agentscope.durable.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.DurableTypes.ToolOutputDelta;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.worker.ExecutionStore.Work;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Isolates best-effort display traffic from provider calls and durable decisions. */
final class WorkerPreviews implements AutoCloseable {
    private final LiveEvents transport;
    private final ThreadPoolExecutor sender;
    private final ThreadPoolExecutor readers;

    WorkerPreviews(LiveEvents transport) {
        this.transport = transport;
        sender = transport == null ? null : executor(1, "durable-hands-previews");
        readers = transport == null ? null : executor(2, "durable-hands-output");
    }

    private static ThreadPoolExecutor executor(int workers, String name) {
        return new ThreadPoolExecutor(
                workers,
                workers,
                0,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256),
                task -> {
                    var thread = new Thread(task, name);
                    thread.setDaemon(true);
                    return thread;
                });
    }

    Stream stream(Work work) {
        return new Stream(work);
    }

    final class Stream implements Executor.Preview {
        private final Work work;
        private long sequence;
        private long offset;
        private volatile boolean stopped;
        private boolean reading;
        private boolean sealed;

        Stream(Work work) {
            this.work = work;
        }

        synchronized void stop() {
            stopped = true;
        }

        @Override
        public void progress(JsonNode detail) {
            status(ExecutionState.RUNNING, detail);
        }

        synchronized void status(ExecutionState state, JsonNode detail) {
            if (!stopped) WorkerPreviews.this.progress(work, ++sequence, state, detail);
        }

        @Override
        public synchronized void output(OutputPage page) {
            if (stopped || sealed) return;
            if (page == null || page.data() == null || page.offset() != offset) return;
            if (page.data().length() > 65536) {
                // A large display frame can be dropped without polling the same bytes forever.
                if (page.nextOffset() > offset && page.nextOffset() <= page.size()) {
                    offset = page.nextOffset();
                    sealed = page.terminal() && offset == page.size();
                }
                return;
            }
            try {
                ExecutionMessages.validate(page);
            } catch (RuntimeException invalid) {
                return;
            }
            offset = page.nextOffset();
            sealed = page.terminal();
            if (!page.data().isEmpty()) WorkerPreviews.this.output(work, ++sequence, page);
        }

        synchronized void read(Executor provider) {
            if (reading || sealed || stopped) return;
            reading = true;
            long from = offset;
            try {
                readers.execute(
                        () -> {
                            try {
                                if (!stopped) output(provider.output(work.request(), from));
                            } catch (RuntimeException ignored) {
                                // A later observation can retry this display-only read.
                            } finally {
                                synchronized (this) {
                                    reading = false;
                                }
                            }
                        });
            } catch (RejectedExecutionException saturated) {
                reading = false;
            }
        }
    }

    boolean enabled() {
        return sender != null;
    }

    void progress(Work work, long sequence, ExecutionState state, JsonNode detail) {
        if (!enabled()) return;
        var data =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "callId",
                                        work.request().call().callId(),
                                        "executionId",
                                        work.request().executionId(),
                                        "state",
                                        state.name()));
        if (detail != null) {
            if (detail.toString().length() > 65536) return;
            data.set("progress", detail.deepCopy());
        }
        publish(work, sequence, "tool.progress.delta", data);
    }

    void output(Work work, long sequence, OutputPage page) {
        if (!enabled()) return;
        publish(
                work,
                sequence,
                ToolOutputDelta.TYPE,
                DurableJson.value(
                        new ToolOutputDelta(
                                work.request().call().callId(),
                                work.request().executionId(),
                                work.epoch(),
                                sequence,
                                page.offset(),
                                page.nextOffset(),
                                page.data())));
    }

    private void publish(Work work, long sequence, String type, JsonNode payload) {
        var request = work.request();
        var origin = request.call().origin();
        var data = (ObjectNode) payload;
        data.put("workerGeneration", work.epoch());
        data.put("previewSequence", sequence);
        var event =
                new LiveEvent(
                        "1",
                        request.executionId() + ":" + work.epoch() + ":" + sequence,
                        request.session(),
                        request.thread().threadId(),
                        request.turnId(),
                        origin == null ? null : origin.runId(),
                        origin == null ? null : origin.stepId(),
                        System.currentTimeMillis(),
                        type,
                        data);
        try {
            sender.execute(
                    () -> {
                        try {
                            transport.publish(event);
                        } catch (RuntimeException ignored) {
                            /* Display transport is optional. */
                        }
                    });
        } catch (RejectedExecutionException saturated) {
            /* Drop a preview on overload. */
        }
    }

    @Override
    public void close() {
        if (sender != null) {
            readers.shutdownNow();
            sender.shutdownNow();
        }
    }
}
