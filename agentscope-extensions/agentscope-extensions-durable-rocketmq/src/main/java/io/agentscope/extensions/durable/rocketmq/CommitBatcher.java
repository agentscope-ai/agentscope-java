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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Coalesces independent operations while callers wait for their durable outcome. */
final class CommitBatcher<I, O> implements AutoCloseable {
    private static final long BATCH_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    private record Submission<I, O>(I input, long queuedAt, CompletableFuture<O> result) {}

    private final ArrayBlockingQueue<Submission<I, O>> pending;
    private final int limit;
    private final Function<List<I>, List<O>> commit;
    private final Thread thread;
    private boolean closed;

    CommitBatcher(String name, int limit, int capacity, Function<List<I>, List<O>> commit) {
        this.limit = limit;
        this.commit = commit;
        pending = new ArrayBlockingQueue<>(capacity);
        thread = new Thread(this::run, name);
        thread.setDaemon(true);
        thread.start();
    }

    O submit(I input) {
        return submit(input, false);
    }

    /** A full queue of independent confirmations can be committed by an existing sender. */
    O submitCooperatively(I input) {
        return submit(input, true);
    }

    private O submit(I input, boolean help) {
        List<Submission<I, O>> batch = null;
        var result = new CompletableFuture<O>();
        synchronized (pending) {
            if (closed || !pending.offer(new Submission<>(input, System.nanoTime(), result)))
                throw unavailable("Durable commit queue is full or closed", null);
            if (help && pending.size() >= limit) {
                batch = new ArrayList<>(limit);
                pending.drainTo(batch, limit);
            }
        }
        if (batch != null && !batch.isEmpty()) complete(batch);
        try {
            return result.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable("Interrupted while awaiting durable commit", interrupted);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof RuntimeException failure) throw failure;
            if (error.getCause() instanceof Error failure) throw failure;
            throw unavailable("Durable commit failed", error.getCause());
        }
    }

    private void run() {
        var batch = new ArrayList<Submission<I, O>>(limit);
        try {
            while (!Thread.currentThread().isInterrupted()) {
                var first = pending.take();
                batch.add(first);
                long deadline = first.queuedAt() + BATCH_WAIT_NANOS;
                pending.drainTo(batch, limit - 1);
                while (batch.size() < limit) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    var next = pending.poll(remaining, TimeUnit.NANOSECONDS);
                    if (next == null) break;
                    batch.add(next);
                }
                complete(batch);
                batch.clear();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            var failure = unavailable("Durable commit queue stopped", null);
            synchronized (pending) {
                closed = true;
                pending.drainTo(batch);
            }
            batch.forEach(item -> item.result().completeExceptionally(failure));
        }
    }

    private void complete(List<Submission<I, O>> batch) {
        try {
            var results = commit.apply(batch.stream().map(Submission::input).toList());
            if (results.size() != batch.size())
                throw new IllegalStateException("Incomplete durable batch result");
            for (int i = 0; i < batch.size(); i++) batch.get(i).result().complete(results.get(i));
        } catch (RuntimeException | Error failure) {
            for (var item : batch) item.result().completeExceptionally(failure);
            if (failure instanceof Error fatal) throw fatal;
        }
    }

    private static DurableException unavailable(String message, Throwable cause) {
        return new DurableException(DurableException.Code.UNAVAILABLE, message, cause);
    }

    @Override
    public void close() {
        synchronized (pending) {
            closed = true;
        }
        thread.interrupt();
    }
}
