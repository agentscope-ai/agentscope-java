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
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ManagedExecutor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.extensions.durable.rocketmq.RocketMqLoop.Subscription;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;

/** Brain-side remote execution over RocketMQ, bound and managed by DurableRuntime. */
public final class RocketMqRemoteExecutor implements ManagedExecutor, BatchDispatchExecutor {
    private final Builder configuration;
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
                                configuration.receiveBatchSize);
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
                        batch ->
                                loop.sendAsync(
                                        topology.commands(),
                                        RocketMqLiteRouting.session(
                                                batch.requests().get(0).session()),
                                        batch.batchId(),
                                        batch),
                        command ->
                                loop.sendAsync(
                                        topology.controls(),
                                        RocketMqLiteRouting.session(command.request().session()),
                                        command.commandId(),
                                        command),
                        configuration.retry,
                        configuration.responseTimeout,
                        liveEvents);
    }

    @Override
    public synchronized void open() {
        bound();
        loop.start(
                (value, message) -> {
                    DurableProtocol.validate("executionEvent", value);
                    var event = DurableJson.convert(value, Event.class);
                    RocketMqLiteRouting.require(
                            message,
                            RocketMqLiteRouting.execution(event.request()),
                            event.eventId());
                    executor.receive(event);
                },
                () -> executor.tick(loop::report),
                configuration.interval);
    }

    @Override
    public Capabilities capabilities() {
        return executor == null
                ? new Capabilities(true, true, true, true)
                : executor.capabilities();
    }

    @Override
    public boolean supportsBackgroundExecution() {
        return executor != null;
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
        var batch = executor.stageBatch(lease, requests);
        if (batch != null) loop.wake(batch.batchId(), () -> executor.publish(batch));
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
        private int receiveBatchSize = 16;
        private Duration interval = Duration.ofSeconds(2);
        private Duration retry = Duration.ofSeconds(5);
        private Duration responseTimeout = Duration.ofSeconds(30);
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

        public Builder pollInterval(Duration value) {
            interval = positive(value);
            return this;
        }

        public Builder retryInterval(Duration value) {
            retry = positive(value);
            return this;
        }

        /** Time without a new execution event before requesting a status or event replay. */
        public Builder responseTimeout(Duration value) {
            responseTimeout = Objects.requireNonNull(value);
            if (value.toMillis() < 1)
                throw new IllegalArgumentException("Positive response timeout required");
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
