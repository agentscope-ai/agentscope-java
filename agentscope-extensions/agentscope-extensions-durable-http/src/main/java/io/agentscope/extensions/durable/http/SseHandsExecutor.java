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

package io.agentscope.extensions.durable.http;

import com.sun.net.httpserver.HttpHandler;
import io.agentscope.durable.BatchDispatchExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ManagedExecutor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.extensions.durable.http.HandsMailbox.Message;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Brain-side executor for a pool of outbound SSE Hands workers. */
public final class SseHandsExecutor implements ManagedExecutor, BatchDispatchExecutor {
    private final Duration pollInterval;
    private final Duration deliveryLease;
    private final Duration retryInterval;
    private final Duration responseTimeout;
    private final ScheduledExecutorService dispatch =
            Executors.newSingleThreadScheduledExecutor(
                    task -> {
                        var thread = new Thread(task, "durable-hands-sse-dispatch");
                        thread.setDaemon(true);
                        return thread;
                    });
    private QueuedExecutor executor;
    private HandsMailbox mailbox;
    private boolean started;

    public SseHandsExecutor() {
        this(
                Duration.ofMillis(250),
                Duration.ofSeconds(15),
                Duration.ofSeconds(5),
                Duration.ofSeconds(30));
    }

    public SseHandsExecutor(
            Duration pollInterval,
            Duration deliveryLease,
            Duration retryInterval,
            Duration responseTimeout) {
        this.pollInterval = positive(pollInterval);
        this.deliveryLease = positive(deliveryLease);
        this.retryInterval = positive(retryInterval);
        this.responseTimeout = positive(responseTimeout);
    }

    @Override
    public synchronized void bind(String route, SessionBackend backend, LiveEvents liveEvents) {
        if (executor != null)
            throw new IllegalStateException("SSE Hands executor is already bound");
        var storage =
                backend.localStorage()
                        .orElseThrow(
                                () ->
                                        new DurableException(
                                                DurableException.Code.INCOMPATIBLE,
                                                "SSE Hands requires local durable storage"));
        mailbox = new HandsMailbox(storage.records(), route, deliveryLease);
        executor =
                new QueuedExecutor(
                        route,
                        storage.records(),
                        backend,
                        publication -> {
                            var batch = publication.batch();
                            mailbox.publish(new Message(batch, null));
                            executor.acknowledge(batch);
                        },
                        control -> {
                            mailbox.publish(new Message(null, control));
                            executor.acknowledgeCancellation(control);
                        },
                        retryInterval,
                        responseTimeout,
                        liveEvents);
    }

    /**
     * Mount on a private HTTP context. Use one context per route and authorize the corresponding
     * Worker pool on every request.
     */
    public HttpHandler handler(SessionBackendHandler.Authorizer authorizer) {
        return new SseHandsHandler(
                mailbox, bound(), authorizer, pollInterval, dispatch::isShutdown);
    }

    @Override
    public synchronized void open() {
        var queued = bound();
        if (started) return;
        dispatch.scheduleWithFixedDelay(
                () -> {
                    try {
                        queued.tick(SseHandsExecutor::report);
                    } catch (RuntimeException error) {
                        report(error);
                    }
                },
                0,
                pollInterval.toMillis(),
                TimeUnit.MILLISECONDS);
        started = true;
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(true, true, true, true);
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        HandsMailbox.checkedRequestSize(request);
        return bound().startExecution(request);
    }

    @Override
    public void dispatchBatch(Lease lease, List<ExecutionRequest> requests) {
        var queued = bound();
        // Keep one fenced staging transaction. Only transport deliveries are partitioned.
        requests.forEach(HandsMailbox::checkedRequestSize);
        var batch = queued.stageBatch(lease, requests);
        if (batch != null) {
            try {
                queued.publish(batch);
            } catch (RuntimeException error) {
                // The staged request is already durable. Discovery repairs the publication.
                report(error);
            }
        }
    }

    @Override
    public ExecutionResult query(ExecutionRequest request, String handle) {
        return bound().query(request, handle);
    }

    @Override
    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return bound().cancel(request, handle);
    }

    @Override
    public OutputPage output(ExecutionRequest request, long offset) {
        return bound().output(request, offset);
    }

    private QueuedExecutor bound() {
        return Objects.requireNonNull(executor, "Register SSE Hands with DurableRuntime first");
    }

    @Override
    public synchronized void close() {
        dispatch.shutdownNow();
    }

    static Duration positive(Duration interval) {
        if (interval.toMillis() < 1)
            throw new IllegalArgumentException("Positive interval required");
        return interval;
    }

    static void report(Throwable error) {
        System.getLogger(SseHandsExecutor.class.getName())
                .log(System.Logger.Level.WARNING, "Durable SSE Hands transfer failed", error);
    }
}
