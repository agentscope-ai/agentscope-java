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
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ManagedExecutor;
import io.agentscope.durable.QueuedExecutor;
import io.agentscope.durable.QueuedExecutor.Publication;
import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.durable.rocketmq.RocketMqLoop.Subscription;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;

/** Brain-side remote execution over RocketMQ, bound and managed by DurableRuntime. */
public final class RocketMqRemoteExecutor implements ManagedExecutor, BatchDispatchExecutor {
    private static final int PUBLICATION_LIMIT = 2048;
    private final Builder configuration;
    private final PublicationCapacity commands;
    private final PublicationCapacity cancellations;
    private final PublicationReceipts confirmations;
    private final Set<String> receivedAcks = ConcurrentHashMap.newKeySet();
    private RocketMqTopology.Route topology;
    private RocketMqLoop loop;
    private QueuedExecutor executor;
    private Producer producer;
    private boolean ownsClients;

    private RocketMqRemoteExecutor(Builder builder) {
        configuration = builder;
        commands = new PublicationCapacity(builder.publicationLimit);
        cancellations = new PublicationCapacity(builder.publicationLimit);
        confirmations =
                new PublicationReceipts(
                        "durable-command-confirm", builder.consumptionThreads, builder.retry);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public synchronized void bind(String route, SessionBackend backend) {
        if (executor != null) throw new IllegalStateException("RocketMQ executor is already bound");
        var storage =
                backend.localStorage()
                        .orElseThrow(
                                () ->
                                        new DurableException(
                                                DurableException.Code.INCOMPATIBLE,
                                                "RocketMQ execution requires local durable"
                                                        + " storage"));
        topology = RocketMqTopology.route(configuration.namespace, route);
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
                        publication -> {
                            try (var permit = commands.acquire()) {
                                sendBatch(publication, permit);
                            }
                        },
                        command -> {
                            try (var permit = cancellations.acquire()) {
                                sendControl(command, permit);
                            }
                        },
                        configuration.retry,
                        publicationLease());
    }

    private Duration publicationLease() {
        // Keep the reservation through the SDK's normal request retries and receipt handoff.
        var timeout =
                configuration.clientConfiguration == null
                        ? Duration.ofSeconds(3)
                        : configuration.clientConfiguration.getRequestTimeout();
        return timeout.multipliedBy(4).plus(configuration.retry);
    }

    private void sendBatch(Publication publication, PublicationCapacity.Permit permit) {
        var batch = publication.batch();
        if (receivedAcks.contains(batch.batchId())) return;
        var first = batch.requests().get(0);
        var timing = ExecutionTransferEvent.start("command-send");
        if (timing != null) {
            timing.request(first);
            timing.batchId = batch.batchId();
            timing.kind = "EXECUTE";
        }
        var sending =
                loop.sendAsync(
                        topology.commands(),
                        RocketMqLiteRouting.session(first.session()),
                        batch.batchId(),
                        batch);
        onReceipt(
                sending,
                timing,
                commands,
                batch.batchId(),
                permit,
                error -> {
                    if (error == null) executor.acknowledge(batch);
                    else executor.publicationFailed(publication);
                });
    }

    private void sendControl(Command command, PublicationCapacity.Permit permit) {
        if (receivedAcks.contains(command.commandId())) return;
        var timing = ExecutionTransferEvent.start("control-send");
        if (timing != null) timing.control(command);
        var sending =
                loop.sendAsync(
                        topology.controls(),
                        RocketMqLiteRouting.session(command.request().session()),
                        command.commandId(),
                        command);
        onReceipt(
                sending,
                timing,
                cancellations,
                command.commandId(),
                permit,
                error -> {
                    if (error == null) executor.acknowledgeCancellation(command);
                });
    }

    private void onReceipt(
            CompletableFuture<SendReceipt> sending,
            ExecutionTransferEvent timing,
            PublicationCapacity capacity,
            String id,
            PublicationCapacity.Permit permit,
            Consumer<Throwable> commit) {
        // The SDK callback never waits for storage or for a repair tick.
        sending.whenComplete(
                (receipt, error) -> {
                    if (timing != null) {
                        if (error == null) {
                            timing.outcome = "confirmed";
                            if (receipt != null)
                                timing.messageId = String.valueOf(receipt.getMessageId());
                        }
                        timing.commit();
                    }
                    if (error == null) receivedAcks.add(id);
                    confirmations.submit(
                            () -> commit.accept(error),
                            failure -> {
                                if (error == null) receivedAcks.remove(id);
                                capacity.complete();
                                if (failure != null) loop.report(failure);
                            },
                            loop::report);
                });
        permit.transfer();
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
                        if (drainDue) executor.drainReceived(batch.request());
                    } finally {
                        for (var timing : timings) {
                            if (timing == null) continue;
                            if (processed) timing.outcome = "processed";
                            timing.commit();
                        }
                    }
                },
                this::recover,
                configuration.interval);
    }

    private void recover() {
        executor.repairCancellations(
                pending -> {
                    try (var permit = cancellations.tryAcquire()) {
                        if (permit == null) return false;
                        pending.publish(command -> sendControl(command, permit));
                        return true;
                    }
                },
                loop::report);
        executor.repairCommands(
                pending -> {
                    try (var permit = commands.tryAcquire()) {
                        if (permit == null) return false;
                        pending.publish(publication -> sendBatch(publication, permit));
                        return true;
                    }
                },
                loop::report);
    }

    @Override
    public Capabilities capabilities() {
        return executor == null
                ? new Capabilities(true, true, true, false)
                : executor.capabilities();
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        bound().ensureOpen();
        try (var permit = commands.acquire()) {
            var staged = executor.stageExecution(request);
            if (staged.publication() != null) sendBatch(staged.publication(), permit);
            return staged.results().get(0);
        }
    }

    @Override
    public void dispatchBatch(Lease lease, List<ExecutionRequest> requests) {
        bound().ensureOpen();
        try (var permit = commands.acquire()) {
            var publication = executor.stageBatch(lease, requests);
            if (publication != null) sendBatch(publication, permit);
        }
    }

    @Override
    public boolean dispatchCancellation(Lease lease, ExecutionRequest request) {
        bound().ensureOpen();
        try (var permit = cancellations.acquire()) {
            var command = executor.stageCancellation(lease, request);
            if (command != null) {
                try {
                    sendControl(command, permit);
                } catch (RuntimeException failure) {
                    // The durable outbox will retry. Do not charge the Turn for a send failure.
                    loop.report(failure);
                }
            }
            return true;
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
        try (var permit = cancellations.acquire()) {
            var staged = executor.stageCancellation(request);
            if (staged.command() != null) sendControl(staged.command(), permit);
            return staged.result();
        }
    }

    private RocketMqLoop bound() {
        var value = loop;
        if (value == null)
            throw new IllegalStateException("Register RocketMqRemoteExecutor with DurableRuntime");
        return value;
    }

    @Override
    public synchronized void close() {
        commands.close();
        cancellations.close();
        if (loop != null) loop.close();
        confirmations.close();
        receivedAcks.clear();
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
        private int publicationLimit = PUBLICATION_LIMIT;

        /** Maximum outstanding sends through durable confirmation, independently for EXECUTE and CANCEL. */
        public Builder publicationLimit(int value) {
            if (value < 1 || value > Integer.MAX_VALUE - 1)
                throw new IllegalArgumentException("Invalid publication limit");
            publicationLimit = value;
            return this;
        }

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
