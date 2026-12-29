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
package io.agentscope.durable.agentscope;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.ModelRequestObserver;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableException.Code;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ModelExecutionStore;
import io.agentscope.durable.ModelExecutionStore.Lease;
import io.agentscope.durable.ModelExecutions.Key;
import io.agentscope.durable.ModelExecutions.Outcome;
import io.agentscope.durable.ModelExecutions.Status;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** An explicitly started, bounded Model Worker. One instance executes one call at a time. */
public final class ModelWorker implements AutoCloseable {
    /** The Worker host applies its display policy before a provider chunk reaches subscribers. */
    public record Previews(
            LiveEvents events,
            BiFunction<QueuedModelRequest, ChatResponse, List<ContentBlock>> project) {
        public Previews {
            Objects.requireNonNull(events);
            Objects.requireNonNull(project);
        }
    }

    private final Previews previews;
    private final ModelExecutionStore store;
    private final String route;
    private final ModelExecutor executor;
    private final Duration leaseDuration;
    private final Duration pollInterval;
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Sinks.Empty<Void> stopped = Sinks.empty();
    private AutoCloseable listener;
    private Disposable loop;

    public ModelWorker(ModelExecutionStore store, String route, ModelExecutor executor) {
        this(
                store,
                route,
                executor,
                Duration.ofSeconds(30),
                store.wakeups() instanceof ModelExecutionStore.Notifications
                        ? Duration.ofSeconds(2)
                        : Duration.ofMillis(100));
    }

    public ModelWorker(
            ModelExecutionStore store,
            String route,
            ModelExecutor executor,
            Duration leaseDuration,
            Duration pollInterval) {
        this(store, route, executor, leaseDuration, pollInterval, null);
    }

    public ModelWorker(
            ModelExecutionStore store,
            String route,
            ModelExecutor executor,
            Duration leaseDuration,
            Duration pollInterval,
            Previews previews) {
        this.previews = previews;
        this.store = Objects.requireNonNull(store, "store");
        this.route = DurableJson.text(route, "model route");
        this.executor = Objects.requireNonNull(executor, "executor");
        if (leaseDuration.toMillis() < 100 || pollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Invalid Model Worker timing");
        this.leaseDuration = leaseDuration;
        this.pollInterval = pollInterval;
    }

    public synchronized void start() {
        if (closed.get()) throw new IllegalStateException("Model Worker is closed");
        if (loop != null) return;
        Sinks.Many<Optional<Key>> hints =
                Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(64));
        try {
            // Bound queued hints even when the provider stalls. Discovery repairs overflow.
            listener = store.subscribeReady(route, hints::tryEmitNext);
        } catch (RuntimeException error) {
            report(error);
        }
        loop =
                Flux.merge(
                                1,
                                Flux.interval(Duration.ZERO, pollInterval)
                                        .onBackpressureDrop()
                                        .map(ignored -> Optional.<Key>empty()),
                                hints.asFlux())
                        .concatMap(
                                key ->
                                        Mono.fromRunnable(() -> tick(key))
                                                .subscribeOn(Schedulers.boundedElastic())
                                                .onErrorResume(
                                                        error -> {
                                                            report(error);
                                                            return Mono.empty();
                                                        }),
                                1)
                        .subscribe();
    }

    /** Processes at most one execution on the calling worker thread. */
    public void tick() {
        tick(Optional.empty());
    }

    private void tick(Optional<Key> hint) {
        if (closed.get() || !active.compareAndSet(false, true)) return;
        try {
            for (var key : hint.map(List::of).orElseGet(() -> store.ready(route, 16))) {
                var lease = store.claim(key, route, UUID.randomUUID().toString(), leaseDuration);
                if (lease.isPresent()) {
                    execute(lease.get());
                    return;
                }
            }
        } finally {
            active.set(false);
        }
    }

    private void execute(Lease lease) {
        var key = lease.request().key();
        QueuedModelRequest request;
        try {
            request = DurableJson.convert(lease.request().payload(), QueuedModelRequest.class);
            if (!request.executionKey().equals(key))
                throw new DurableException(Code.INVALID, "Model payload identity differs");
        } catch (IllegalArgumentException | DurableException error) {
            store.complete(lease, new Outcome(Status.FAILED, "Invalid model request", false), null);
            return;
        }
        var heartbeat =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> {
                            var thread = new Thread(runnable, "durable-model-heartbeat");
                            thread.setDaemon(true);
                            return thread;
                        });
        var lost = Sinks.<Void>empty();
        long interval = leaseDuration.toMillis() / 3;
        try {
            store.begin(lease);
            heartbeat.scheduleWithFixedDelay(
                    () -> {
                        try {
                            store.renew(lease, leaseDuration);
                        } catch (RuntimeException error) {
                            lost.tryEmitEmpty();
                            if (!(error instanceof DurableException failure
                                    && failure.code() == Code.FENCED)) report(error);
                        }
                    },
                    interval,
                    interval,
                    TimeUnit.MILLISECONDS);
            var capture = new ModelCapture();
            // Provider retries may follow metadata-only chunks. Keep capture fields attempt-local.
            ModelRequestObserver attemptObserver =
                    (source, model, provider) -> {
                        capture.nextAttempt();
                        return source;
                    };
            var previewSequence = new AtomicLong();
            Flux.defer(() -> executor.execute(request))
                    .contextWrite(
                            context -> context.put(ModelRequestObserver.class, attemptObserver))
                    .doOnNext(
                            chunk -> {
                                capture.accept(chunk);
                                publishPreview(request, lease.epoch(), previewSequence, chunk);
                            })
                    .materialize()
                    .filter(signal -> !signal.isOnNext())
                    .concatMap(
                            signal ->
                                    Mono.fromRunnable(
                                                    () -> {
                                                        if (signal.isOnComplete()) {
                                                            store.complete(
                                                                    lease,
                                                                    new Outcome(
                                                                            Status.SUCCEEDED,
                                                                            null,
                                                                            false),
                                                                    DurableJson.parse(
                                                                            JsonUtils.getJsonCodec()
                                                                                    .toJson(
                                                                                            capture
                                                                                                    .finalResponse())));
                                                        } else {
                                                            var error =
                                                                    Objects.requireNonNull(
                                                                            signal.getThrowable());
                                                            store.complete(
                                                                    lease,
                                                                    new Outcome(
                                                                            Status.FAILED,
                                                                            error.getClass()
                                                                                    .getSimpleName(),
                                                                            ExecutionConfig
                                                                                    .RETRYABLE_ERRORS
                                                                                    .test(error)),
                                                                    null);
                                                        }
                                                    })
                                            .subscribeOn(Schedulers.boundedElastic()),
                            1)
                    .takeUntilOther(Mono.firstWithSignal(lost.asMono(), stopped.asMono()))
                    .then()
                    .block();
        } finally {
            heartbeat.shutdownNow();
        }
    }

    private void publishPreview(
            QueuedModelRequest request, long generation, AtomicLong sequence, ChatResponse chunk) {
        var target = request.preview();
        if (previews == null || target == null) return;
        try {
            for (var block : previews.project().apply(request, chunk)) {
                String text;
                String type;
                String blockId;
                if (block instanceof TextBlock value) {
                    text = value.getText();
                    type = "message.delta";
                    blockId = "text";
                } else if (target.thinking() && block instanceof ThinkingBlock value) {
                    text = value.getThinking();
                    type = "thinking.delta";
                    blockId = "thinking";
                } else continue;
                if (text == null || text.isEmpty()) continue;
                long position = sequence.incrementAndGet();
                previews.events()
                        .publish(
                                new LiveEvent(
                                        "1",
                                        request.callId() + ":" + generation + ":" + position,
                                        request.thread().session(),
                                        request.thread().threadId(),
                                        request.turnId(),
                                        target.runId(),
                                        target.stepId(),
                                        System.currentTimeMillis(),
                                        type,
                                        DurableJson.value(
                                                Map.of(
                                                        "messageId",
                                                        target.messageId(),
                                                        "blockId",
                                                        blockId,
                                                        "text",
                                                        text,
                                                        "attempt",
                                                        target.attempt(),
                                                        "revision",
                                                        0,
                                                        "workerGeneration",
                                                        generation,
                                                        "previewSequence",
                                                        position))));
            }
        } catch (RuntimeException error) {
            report(error);
        }
    }

    private static void report(Throwable error) {
        System.getLogger(ModelWorker.class.getName())
                .log(System.Logger.Level.WARNING, "Model Worker operation failed", error);
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        stopped.tryEmitEmpty();
        if (loop != null) loop.dispose();
        if (listener != null) {
            try {
                listener.close();
            } catch (Exception error) {
                report(error);
            }
        }
    }
}
