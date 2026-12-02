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

import io.agentscope.durable.BatchDispatchExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ManagedExecutor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.durable.worker.QueuedExecutor.Publication;
import io.agentscope.extensions.durable.rocketmq.RocketMqLoop.Subscription;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;

/** Brain-side remote execution over RocketMQ, bound and managed by DurableRuntime. */
public final class RocketMqRemoteExecutor implements ManagedExecutor, BatchDispatchExecutor {
    private static final int PUBLICATION_LIMIT = 2048;
    private final Builder configuration;
    private final Semaphore publicationSlots = new Semaphore(PUBLICATION_LIMIT);
    private final Semaphore cancellationSlots = new Semaphore(PUBLICATION_LIMIT);
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private RocketMqLoop loop;
    private QueuedExecutor executor;
    private Producer producer;
    private boolean ownsClients;

    private RocketMqRemoteExecutor(Builder builder) {
        configuration = builder;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public synchronized void bind(String route, SessionBackend backend, LiveEvents liveEvents) {
        if (executor != null) throw new IllegalStateException("RocketMQ executor is already bound");
        var storage =
                backend.localStorage()
                        .orElseThrow(
                                () ->
                                        new DurableException(
                                                DurableException.Code.INCOMPATIBLE,
                                                "RocketMQ execution requires local durable"
                                                        + " storage"));
        var topology = RocketMqTopology.route(configuration.namespace, route);
        ClientServiceProvider provider = configuration.provider;
        if (configuration.producer == null) {
            ownsClients = true;
            try {
                producer =
                        provider.newProducerBuilder()
                                .setClientConfiguration(configuration.clientConfiguration)
                                .setTopics(topology.commands(), topology.controls())
                                .build();
            } catch (Exception error) {
                closeClients();
                throw new DurableException(
                        DurableException.Code.UNAVAILABLE,
                        "Cannot create RocketMQ execution clients",
                        error);
            }
        } else {
            producer = configuration.producer;
        }
        Subscription subscription =
                configuration.consumer != null
                        ? configuration.consumer
                        : RocketMqLoop.subscription(
                                provider,
                                configuration.clientConfiguration,
                                topology.updates(),
                                topology.brainConsumerGroup(),
                                configuration.receiveBatchSize,
                                configuration.receiveCacheBytes,
                                Math.min(
                                        configuration.receiveBatchSize,
                                        configuration.consumptionThreads),
                                null);
        loop =
                new RocketMqLoop(
                        provider,
                        producer,
                        subscription,
                        topology.updates(),
                        configuration.errors,
                        storage.objects(),
                        storage.records());
        executor =
                new QueuedExecutor(
                        route,
                        storage.records(),
                        backend,
                        publication -> sendBatch(topology.commands(), publication),
                        command -> sendControl(topology.controls(), command),
                        configuration.retry,
                        publicationLease(),
                        liveEvents);
    }

    private Duration publicationLease() {
        // Keep the reservation through the SDK's normal request retries and receipt handoff.
        var timeout =
                configuration.clientConfiguration == null
                        ? Duration.ofSeconds(3)
                        : configuration.clientConfiguration.getRequestTimeout();
        return timeout.multipliedBy(4).plus(configuration.retry);
    }

    private void sendBatch(String topic, Publication publication) {
        if (!publicationSlots.tryAcquire()) {
            executor.publicationFailed(publication);
            return;
        }
        var batch = publication.batch();
        var timing = ExecutionTransferEvent.start("command-send");
        if (timing != null) {
            timing.request(batch.requests().get(0));
            timing.batchId = batch.batchId();
            timing.kind = "EXECUTE";
        }
        try {
            loop.sendAsync(
                            topic,
                            RocketMqLiteRouting.session(batch.requests().get(0).session()),
                            batch.batchId(),
                            batch)
                    .whenComplete(
                            (receipt, error) -> {
                                if (timing != null) {
                                    if (error == null) {
                                        timing.outcome = "confirmed";
                                        if (receipt != null)
                                            timing.messageId =
                                                    String.valueOf(receipt.getMessageId());
                                    }
                                    timing.commit();
                                }
                                completePublication(
                                        () -> {
                                            if (error == null) executor.acknowledge(batch);
                                            else executor.publicationFailed(publication);
                                            publicationSlots.release();
                                        });
                            });
        } catch (RuntimeException error) {
            publicationSlots.release();
            if (timing != null) timing.commit();
            throw error;
        }
    }

    private void completePublication(Runnable completion) {
        completions.add(completion);
        loop.wake("execution-publication-completions", this::applyCompletions);
    }

    private void applyCompletions() {
        for (int applied = 0; applied < 100; applied++) {
            var completion = completions.peek();
            if (completion == null) return;
            completion.run();
            completions.remove();
        }
    }

    private void sendControl(String topic, Command command) {
        if (!cancellationSlots.tryAcquire()) return;
        var timing = ExecutionTransferEvent.start("control-send");
        if (timing != null) timing.control(command);
        try {
            loop.sendAsync(
                            topic,
                            RocketMqLiteRouting.session(command.request().session()),
                            command.commandId(),
                            command)
                    .whenComplete(
                            (receipt, error) -> {
                                if (timing != null) {
                                    if (error == null) {
                                        timing.outcome = "confirmed";
                                        if (receipt != null)
                                            timing.messageId = receipt.getMessageId().toString();
                                    }
                                    timing.commit();
                                }
                                if (error == null) {
                                    completePublication(
                                            () -> {
                                                executor.acknowledgeCancellation(command);
                                                cancellationSlots.release();
                                            });
                                } else {
                                    cancellationSlots.release();
                                    loop.report(error);
                                }
                            });
        } catch (RuntimeException error) {
            cancellationSlots.release();
            if (timing != null) timing.commit();
            throw error;
        }
    }

    @Override
    public synchronized void open() {
        bound();
        loop.start(
                (value, message) -> {
                    if (!value.isObject()
                            || value.size() != 2
                            || !value.has("request")
                            || !value.has("events"))
                        throw new IllegalArgumentException("Invalid execution update batch");
                    var batch = DurableJson.convert(value, ExecutionUpdates.class);
                    RocketMqLiteRouting.require(
                            message, RocketMqLiteRouting.execution(batch.request()), batch.key());
                    var timings =
                            batch.events().stream()
                                    .map(
                                            event -> {
                                                var timing =
                                                        ExecutionTransferEvent.start("receive");
                                                if (timing != null) {
                                                    timing.update(event);
                                                    timing.delivery(message);
                                                }
                                                return timing;
                                            })
                                    .toList();
                    boolean processed = false;
                    try {
                        boolean drainDue = executor.receive(batch.events());
                        processed = true;
                        if (drainDue) wake(batch.request());
                    } finally {
                        for (var timing : timings) {
                            if (timing == null) continue;
                            if (processed) timing.outcome = "processed";
                            timing.commit();
                        }
                    }
                },
                () -> {
                    applyCompletions();
                    executor.tick(loop::report);
                },
                configuration.interval);
    }

    @Override
    public Capabilities capabilities() {
        return executor == null
                ? new Capabilities(true, true, true, true)
                : executor.capabilities();
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        bound().ensureOpen();
        var result = executor.startExecution(request);
        wake(request);
        return result;
    }

    @Override
    public void dispatchBatch(Lease lease, List<ExecutionRequest> requests) {
        bound().ensureOpen();
        var publication = executor.stageBatch(lease, requests);
        if (publication == null) return;
        var batch = publication.batch();
        var timing = ExecutionTransferEvent.start("command-staged");
        if (timing != null) {
            timing.request(batch.requests().get(0));
            timing.batchId = batch.batchId();
            timing.kind = "EXECUTE";
        }
        boolean queued = loop.wake(batch.batchId(), () -> executor.publish(publication));
        if (timing != null) {
            timing.outcome = queued ? "queued" : "awaiting-recovery";
            timing.commit();
        }
    }

    @Override
    public ExecutionResult query(ExecutionRequest request, String handle) {
        bound().ensureOpen();
        return executor.query(request, handle);
    }

    @Override
    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        bound().ensureOpen();
        var result = executor.cancel(request, handle);
        wake(request);
        return result;
    }

    private void wake(ExecutionRequest request) {
        loop.wake(
                RocketMqLiteRouting.execution(request), () -> executor.tick(request, loop::report));
    }

    @Override
    public OutputPage output(ExecutionRequest request, long offset) {
        bound();
        return executor.output(request, offset);
    }

    private RocketMqLoop bound() {
        var value = loop;
        if (value == null)
            throw new IllegalStateException("Register RocketMqRemoteExecutor with DurableRuntime");
        return value;
    }

    @Override
    public synchronized void close() {
        if (loop != null) loop.close();
        closeClients();
    }

    private void closeClients() {
        if (!ownsClients) return;
        close(producer);
        ownsClients = false;
    }

    private static void close(AutoCloseable value) {
        if (value == null) return;
        try {
            value.close();
        } catch (Exception error) {
            System.getLogger(RocketMqRemoteExecutor.class.getName())
                    .log(System.Logger.Level.WARNING, "Cannot close RocketMQ client", error);
        }
    }

    public static final class Builder {
        private String namespace = RocketMqTopology.DEFAULT_NAMESPACE;
        private ClientServiceProvider provider = ClientServiceProvider.loadService();
        private ClientConfiguration clientConfiguration;
        private Producer producer;
        private Subscription consumer;
        private int receiveBatchSize = 128;
        private int receiveCacheBytes = 32 * RocketMqLoop.MAX_BYTES;
        private int consumptionThreads = 32;
        private Duration interval = Duration.ofSeconds(2);
        private Duration retry = Duration.ofSeconds(2);
        private Consumer<Throwable> errors =
                error ->
                        System.getLogger(RocketMqRemoteExecutor.class.getName())
                                .log(System.Logger.Level.WARNING, "Queued execution failed", error);

        private Builder() {}

        /** Optional deployment namespace; route-specific topics and groups are derived from it. */
        public Builder namespace(String value) {
            namespace = Objects.requireNonNull(value);
            return this;
        }

        /** RocketMQ connection only; DurableRuntime supplies storage, route and result delivery. */
        public Builder clientConfiguration(ClientConfiguration value) {
            clientConfiguration = Objects.requireNonNull(value);
            return this;
        }

        Builder clients(
                ClientServiceProvider factory, Producer publisher, Subscription updatesConsumer) {
            provider = Objects.requireNonNull(factory);
            producer = Objects.requireNonNull(publisher);
            consumer = Objects.requireNonNull(updatesConsumer);
            return this;
        }

        public Builder receiveBatchSize(int value) {
            if (value < 1 || value > 1024)
                throw new IllegalArgumentException("Receive batch must be 1..1024");
            receiveBatchSize = value;
            return this;
        }

        /** Byte budget for cached result envelopes, independent of the message count. */
        public Builder receiveCacheBytes(int value) {
            if (value < RocketMqLoop.MAX_BYTES)
                throw new IllegalArgumentException("Result cache must fit a maximum-size frame");
            receiveCacheBytes = value;
            return this;
        }

        /** Concurrent callbacks persisting result envelopes across independent executions. */
        public Builder consumptionThreads(int value) {
            if (value < 1)
                throw new IllegalArgumentException("Consumption threads must be positive");
            consumptionThreads = value;
            return this;
        }

        public Builder pollInterval(Duration value) {
            interval = positive(value);
            return this;
        }

        public Builder retryInterval(Duration value) {
            retry = positive(value);
            return this;
        }

        public Builder onError(Consumer<Throwable> value) {
            errors = Objects.requireNonNull(value);
            return this;
        }

        public RocketMqRemoteExecutor build() {
            if (producer == null)
                Objects.requireNonNull(clientConfiguration, "clientConfiguration");
            return new RocketMqRemoteExecutor(this);
        }

        private static Duration positive(Duration value) {
            if (value.toMillis() < 1)
                throw new IllegalArgumentException("Interval must be positive");
            return value;
        }
    }
}
