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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.Executor;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ModelExecutionStore;
import io.agentscope.durable.ModelExecutions;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.ClaimStatus;
import io.agentscope.durable.SessionBackend.DispatchSchedule;
import io.agentscope.durable.TransactionalModelExecutionStore;
import io.agentscope.durable.TurnDispatch;
import io.agentscope.durable.TurnSchedulingStatistics.Source;
import io.agentscope.durable.TurnSignal;
import io.agentscope.durable.agentscope.ModelWorker;
import io.agentscope.durable.agentscope.QueuedModelRequest;
import io.agentscope.durable.store.ObjectModelOutputStore;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.rocketmq.RocketMqTopology.Subscription;
import io.agentscope.extensions.durable.rocketmq.RocketMqTopology.SubscriptionMode;
import io.agentscope.extensions.durable.rocketmq.RocketMqTopology.TopicType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.LitePushConsumer;
import org.apache.rocketmq.client.apis.consumer.LitePushConsumerBuilder;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumerBuilder;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.ProducerBuilder;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

class RocketMqTurnSchedulerTest {
    @TempDir Path directory;

    @Test
    void deploymentTopologyAndSdkUseTheSameGroupsAndConfiguredDispatchWait() throws Exception {
        var topology = RocketMqTopology.turns("app");
        assertEquals(
                List.of(
                        new Subscription(
                                "app-turn-ready",
                                "app-turn-ready-runner",
                                TopicType.NORMAL,
                                SubscriptionMode.WILDCARD),
                        new Subscription(
                                "app-turn-signal",
                                "app-turn-signal",
                                TopicType.LITE,
                                SubscriptionMode.WILDCARD),
                        new Subscription(
                                "app-turn-owner",
                                "app-turn-owner",
                                TopicType.LITE,
                                SubscriptionMode.EXPLICIT)),
                topology.subscriptions());
        assertEquals(
                List.of(
                        new Subscription(
                                "app-echo-commands",
                                "app-echo-worker",
                                TopicType.LITE,
                                SubscriptionMode.WILDCARD),
                        new Subscription(
                                "app-echo-controls",
                                "app-echo-worker-controls",
                                TopicType.LITE,
                                SubscriptionMode.WILDCARD),
                        new Subscription(
                                "app-echo-updates",
                                "app-echo-brain",
                                TopicType.LITE,
                                SubscriptionMode.WILDCARD)),
                RocketMqTopology.route("app", "echo").subscriptions());
        var config = ClientConfiguration.newBuilder().setEndpoints("localhost:8081").build();
        var interval = Duration.ofSeconds(2);
        var wait = Duration.ofSeconds(4);
        assertEquals(
                new RocketMqTurnScheduler.Options(interval, Duration.ofSeconds(5), 64, 64, wait),
                new RocketMqTurnScheduler.Options(wait));
        var options = new RocketMqTurnScheduler.Options(interval, interval, 1, 1, wait);
        assertEquals(
                Duration.ofSeconds(1),
                new RocketMqTurnScheduler.Options(interval, interval, 1, 1).receiveWait());
        assertThrows(
                IllegalArgumentException.class,
                () -> new RocketMqTurnScheduler.Options(interval, interval, 1, 1, Duration.ZERO));
        var provider = mock(ClientServiceProvider.class);
        var pulls = mock(SimpleConsumerBuilder.class, RETURNS_SELF);
        var push = mock(LitePushConsumerBuilder.class, RETURNS_SELF);
        var producer = mock(ProducerBuilder.class, RETURNS_SELF);
        var publisher = mock(Producer.class);
        var dispatch = mock(SimpleConsumer.class);
        var signals = mock(LitePushConsumer.class);
        when(provider.newSimpleConsumerBuilder()).thenReturn(pulls);
        when(provider.newLitePushConsumerBuilder()).thenReturn(push);
        when(provider.newProducerBuilder()).thenReturn(producer);
        when(pulls.build()).thenReturn(dispatch);
        when(push.build()).thenReturn(signals);
        when(producer.build()).thenReturn(publisher);
        when(dispatch.receive(eq(1), any()))
                .thenAnswer(
                        call -> {
                            Thread.sleep(20);
                            return List.of();
                        });
        try (var service = mockStatic(ClientServiceProvider.class);
                var backend = LocalBackend.open(directory)) {
            service.when(ClientServiceProvider::loadService).thenReturn(provider);
            try (var scheduler = RocketMqTurnScheduler.create(config, "app", options)) {
                scheduler.start(
                        backend,
                        "runner",
                        ignored -> CompletableFuture.completedFuture(false),
                        ignored -> {});
                verify(pulls)
                        .setSubscriptionExpressions(
                                Map.of(topology.dispatch(), FilterExpression.SUB_ALL));
                verify(pulls).setConsumerGroup(topology.runnerGroup());
                verify(pulls).setAwaitDuration(wait);
                verify(push).bindTopic(topology.signal());
                verify(push).setConsumerGroup(topology.signalGroup());
                verify(push).bindTopic(topology.ownerSignal());
                verify(push).setConsumerGroup(topology.ownerGroup());
                verify(signals).subscribeLite(RocketMqLiteRouting.owner("runner"));
            }
        }
    }

    private static HarnessAdapter twoToolAdapter(String route) {
        return new HarnessAdapter() {
            @Override
            public Capabilities capabilities() {
                return new Capabilities(
                        "1",
                        RecoveryBoundary.CHECKPOINT,
                        EventDelivery.COMPLETED,
                        true,
                        List.of("text"));
            }

            @Override
            public void execute(HarnessContext context) {
                var frame = context.frame();
                context.commit(
                        new Commit(
                                "dispatch",
                                frame.turn().revision(),
                                DurableJson.value("checkpoint"),
                                List.of(
                                        new ToolCall("a", route, "first", DurableJson.value(null)),
                                        new ToolCall(
                                                "b", route, "second", DurableJson.value(null))),
                                List.of(),
                                List.of(),
                                List.of(),
                                TurnStatus.WAITING,
                                null,
                                null,
                                null));
            }
        };
    }

    @Test
    void ownerSignalInterruptsADirectExecutorAndPreventsSiblingDispatch() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var starts = new AtomicInteger();
        var stops = new AtomicInteger();
        var adapter = twoToolAdapter("direct");
        Executor direct =
                new Executor() {
                    @Override
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true);
                    }

                    @Override
                    public ExecutionResult startExecution(ExecutionRequest request) {
                        starts.incrementAndGet();
                        started.countDown();
                        try {
                            new CountDownLatch(1).await();
                            throw new AssertionError(
                                    "Expected cancellation to interrupt the original start");
                        } catch (InterruptedException cancelled) {
                            Thread.currentThread().interrupt();
                            interrupted.countDown();
                            return ExecutionResult.unknown("Start interrupted");
                        }
                    }

                    @Override
                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        return ExecutionResult.unknown("Outcome not confirmed");
                    }

                    @Override
                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        stops.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.CANCELLED, request.executionId(), null, null);
                    }
                };
        try (var brain = transport(topology, sent, listeners);
                var publisher = transport(topology, sent, listeners);
                var backend = LocalBackend.open(directory);
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend.withWakeups(brain))
                                .leaseDuration(Duration.ofMinutes(1))
                                .harness("agent", "v1", adapter)
                                .executor("direct", direct)
                                .build();
                var api =
                        DurableRuntime.builder()
                                .backend(backend.withWakeups(publisher))
                                .definition("agent", "v1", "1")
                                .build()) {
            runtime.start();
            var key = new SessionKey("tenant", "s");
            var turn = api.createSession(key, "agent").mainThread().submit("run", "prompt");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            turn.cancel("cancel");
            assertTrue(interrupted.await(3, TimeUnit.SECONDS));
            var outcome =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.CANCELLED, outcome.status());
            assertEquals(1, starts.get());
            assertEquals(1, stops.get());
            assertNull(outcome.recovery());
            assertNull(runtime.lastFailure(turn.threadKey()));
        }
    }

    @Test
    void stageConsumerAcknowledgesOnlyAfterTheDispatchCallbackSucceeds() throws Exception {
        var client = mock(SimpleConsumer.class);
        var message = mock(MessageView.class);
        var result = new CompletableFuture<ConsumeResult>();
        var entered = new CountDownLatch(1);
        when(client.receive(eq(1), any()))
                .thenReturn(List.of(message))
                .thenAnswer(
                        call -> {
                            Thread.sleep(100);
                            return List.of();
                        });
        try (var consumer =
                new RocketMqStageConsumer(
                        client,
                        view -> {
                            entered.countDown();
                            return result.join();
                        },
                        1,
                        1)) {
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                verify(client, never()).ack(message);
                result.complete(ConsumeResult.SUCCESS);
                verify(client, timeout(5000)).ack(message);
            } finally {
                result.complete(ConsumeResult.FAILURE);
            }
        }
    }

    @Test
    void slowVisibilityRenewalDoesNotBlockAnotherDeliveryOrRaceItsOwnAck() throws Exception {
        var client = mock(SimpleConsumer.class);
        var first = mock(MessageView.class);
        var other = mock(MessageView.class);
        var delayed = new CompletableFuture<Void>();
        var finish = new CompletableFuture<ConsumeResult>();
        var received = new LinkedBlockingQueue<List<MessageView>>();
        received.add(List.of(first, other));
        when(client.receive(anyInt(), any())).thenAnswer(call -> received.take());
        when(client.changeInvisibleDurationAsync(eq(first), any())).thenReturn(delayed);
        when(client.changeInvisibleDurationAsync(eq(other), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        try (var consumer =
                new RocketMqStageConsumer(
                        client, view -> finish.join(), 2, 2, Duration.ofMillis(150))) {
            try {
                verify(client, timeout(5000)).changeInvisibleDurationAsync(eq(first), any());
                verify(client, timeout(5000).atLeastOnce())
                        .changeInvisibleDurationAsync(eq(other), any());
                finish.complete(ConsumeResult.SUCCESS);
                verify(client, timeout(5000)).ack(other);
                verify(client, never()).ack(first);
                delayed.complete(null);
                verify(client, timeout(5000)).ack(first);
            } finally {
                delayed.complete(null);
                finish.complete(ConsumeResult.FAILURE);
            }
        }
    }

    @Test
    void stageConsumerRefundsPartialAndEmptyBatchesAndWaitsForOwnership() throws Exception {
        var client = mock(SimpleConsumer.class);
        var first = mock(MessageView.class);
        var second = mock(MessageView.class);
        var requests = new LinkedBlockingQueue<Integer>();
        var responses = new LinkedBlockingQueue<List<MessageView>>();
        var entered = new CountDownLatch(2);
        var firstDecision = new CompletableFuture<ConsumeResult>();
        var secondDecision = new CompletableFuture<ConsumeResult>();
        when(client.receive(anyInt(), any()))
                .thenAnswer(
                        call -> {
                            requests.add(call.getArgument(0));
                            return responses.take();
                        });
        try (var consumer =
                new RocketMqStageConsumer(
                        client,
                        view -> {
                            entered.countDown();
                            return (view == first ? firstDecision : secondDecision).join();
                        },
                        3,
                        3)) {
            try {
                assertEquals(3, requests.poll(2, TimeUnit.SECONDS));
                responses.add(List.of(first, second));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertEquals(1, requests.poll(2, TimeUnit.SECONDS));
                responses.add(List.of());
                assertEquals(1, requests.poll(2, TimeUnit.SECONDS));
                verify(client, never()).ack(any());
                firstDecision.complete(ConsumeResult.SUCCESS);
                secondDecision.complete(ConsumeResult.FAILURE);
                verify(client, timeout(2000)).ack(first);
                verify(client, never()).ack(second);
                // The callback releases its slot after ack returns. An empty poll can
                // complete before either callback has finished releasing its slot.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                Integer batch;
                do {
                    responses.add(List.of());
                    batch =
                            requests.poll(
                                    Math.max(0, deadline - System.nanoTime()),
                                    TimeUnit.NANOSECONDS);
                } while (batch != null && batch != 3 && System.nanoTime() < deadline);
                assertEquals(3, batch);
            } finally {
                firstDecision.complete(ConsumeResult.FAILURE);
                secondDecision.complete(ConsumeResult.FAILURE);
            }
        }
    }

    @Test
    void unresolvedHandoffLeavesBrokerInChargeOfRedelivery() throws Exception {
        var topology = RocketMqTopology.turns("push-recovery");
        var sent = new LinkedBlockingQueue<Message>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var dropped = new CompletableFuture<Boolean>();
        var deliveries = new AtomicInteger();
        var delivered = new CountDownLatch(1);
        var options =
                new RocketMqTurnScheduler.Options(
                        Duration.ofMillis(40), Duration.ofMillis(200), 2, 2);
        try (var scheduler = transport(topology, sent, listeners, options, message -> false);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread = api.createSession(new SessionKey("tenant", "push"), "agent").mainThread();
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> {
                        if (deliveries.incrementAndGet() == 1) {
                            delivered.countDown();
                            return dropped;
                        }
                        return CompletableFuture.completedFuture(
                                backend.claim(dispatch, "recovery", Duration.ofSeconds(30))
                                        .isPresent());
                    },
                    signal -> {});

            var turn = thread.submit("first", "prompt");
            var first = nextDispatch(sent, topology);
            var listener = listeners.get(topology.dispatch());
            var receipt = CompletableFuture.supplyAsync(() -> listener.consume(view(first)));
            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertFalse(receipt.isDone());
            assertEquals(TurnStatus.QUEUED, turn.status().status());

            dropped.complete(false);
            assertEquals(ConsumeResult.FAILURE, receipt.get(2, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (backend.dispatchSchedule(thread.key()).isPresent()
                    && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(backend.dispatchSchedule(thread.key()).isEmpty());
            assertEquals(ConsumeResult.SUCCESS, listener.consume(view(first)));
            assertEquals(TurnStatus.RUNNING, turn.status().status());
            assertEquals(2, deliveries.get());
        } finally {
            dropped.complete(false);
        }
    }

    private static Message nextDispatch(
            LinkedBlockingQueue<Message> messages, RocketMqTopology.Turn topology)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var message = messages.poll(100, TimeUnit.MILLISECONDS);
            if (message != null && topology.dispatch().equals(message.getTopic())) return message;
        }
        throw new AssertionError("Turn dispatch was not published");
    }

    @Test
    void dispatchUsesNormalTopicAndSignalsUseThreadLiteTopic() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var dispatched = new LinkedBlockingQueue<TurnDispatch>();
        try (var scheduler = transport(topology, sent);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread = api.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(dispatched.offer(dispatch)),
                    signal -> {});
            var turn = thread.submit("id", "prompt");
            var work = dispatched.poll(5, TimeUnit.SECONDS);
            assertTrue(work != null, "Turn dispatch was not delivered");
            assertEquals(turn.turnId(), work.turnId());
            assertEquals(thread.key(), work.thread());
            String route = RocketMqLiteRouting.thread(thread.key());
            var first = sent.poll(5, TimeUnit.SECONDS);
            var second = sent.poll(5, TimeUnit.SECONDS);
            assertTrue(first != null && second != null);
            boolean dispatchFirst = topology.dispatch().equals(first.getTopic());
            var dispatchMessage = dispatchFirst ? first : second;
            var signalMessage = dispatchFirst ? second : first;
            assertEquals(topology.dispatch(), dispatchMessage.getTopic());
            assertTrue(dispatchMessage.getLiteTopic().isEmpty());
            assertTrue(dispatchMessage.getKeys().contains(work.id()));
            assertEquals(topology.signal(), signalMessage.getTopic());
            assertEquals(route, signalMessage.getLiteTopic().orElseThrow());
            assertTrue(
                    backend.pendingDispatch(thread.key()).isEmpty(), "reserved send is backed off");
            var lease = backend.claim(work, "worker", Duration.ofSeconds(10)).orElseThrow();
            assertEquals(turn.turnId(), lease.turnId());
            assertEquals(TurnStatus.RUNNING, turn.status().status());
            assertFalse(backend.reserveDispatch(work, Duration.ofSeconds(1)));
            assertTrue(backend.claim(work, "another-worker", Duration.ofSeconds(10)).isEmpty());
        }
    }

    @Test
    void apiOnlyRuntimePublishesDispatchWithoutAConsumerOrSignalRoundTrip() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        try (var scheduler = transport(topology, sent);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread = api.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            var turn = thread.submit("request", "prompt");
            assertTrue(backend.capabilities().messageDrivenScheduling());
            var message = sent.poll(5, TimeUnit.SECONDS);
            assertTrue(message != null, "API-only host did not publish the committed dispatch");
            if (topology.signal().equals(message.getTopic()))
                message = sent.poll(5, TimeUnit.SECONDS);
            assertTrue(message != null, "API-only host did not publish the committed dispatch");
            assertEquals(topology.dispatch(), message.getTopic());
            var dispatch =
                    DurableJson.convert(
                            DurableJson.parse(
                                    StandardCharsets.UTF_8.decode(message.getBody()).toString()),
                            TurnDispatch.class);
            assertEquals(turn.turnId(), dispatch.turnId());
            assertEquals(thread.key(), dispatch.thread());
        }
    }

    @Test
    void terminalHandoffPublishesAnAlreadyReservedSuccessorWithoutMovingItsDeadline()
            throws Exception {
        var topology = RocketMqTopology.turns("handoff");
        var sent = new LinkedBlockingQueue<Message>();
        try (var scheduler = transport(topology, sent);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread =
                    api.createSession(new SessionKey("tenant", "handoff"), "agent").mainThread();
            var first = thread.submit("a", "turn A");
            nextDispatch(sent, topology);
            var owner = backend.claim(thread.key(), "brain", Duration.ofSeconds(20)).orElseThrow();
            var second = thread.submit("b", "turn B");
            assertEquals(TurnStatus.QUEUED, second.status().status());

            var commit =
                    new Commit(
                            "finish-a",
                            backend.frame(owner).turn().revision(),
                            DurableJson.value(null),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.SUCCEEDED,
                            null,
                            DurableJson.value("done"),
                            null);
            var update = backend.commitUpdate(owner, commit);
            assertTrue(update.firstPublication());
            assertEquals(first.turnId(), owner.turnId());
            assertEquals(second.turnId(), update.schedule().dispatch().turnId());
            var dispatch = update.schedule().dispatch();
            assertEquals(0L, update.schedule().delayMillis());
            var message = nextDispatch(sent, topology);
            assertTrue(message.getKeys().contains(dispatch.id()));
            assertTrue(backend.pendingDispatch(thread.key()).isEmpty());
            assertFalse(backend.reserveDispatch(dispatch, Duration.ofSeconds(5)));
            var retry = backend.commitUpdate(owner, commit);
            assertEquals(update.receipt(), retry.receipt());
            assertFalse(retry.firstPublication());
            assertNull(retry.schedule());
            assertEquals(
                    second.turnId(),
                    backend.claim(dispatch, "replacement", Duration.ofSeconds(20))
                            .orElseThrow()
                            .turnId());
            assertTrue(backend.claim(dispatch, "duplicate", Duration.ofSeconds(20)).isEmpty());
        }
    }

    @Test
    void aSlowDispatchAcknowledgementDoesNotBlockAnotherThread() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var producer = mock(Producer.class);
        var sends = new LinkedBlockingQueue<Message>();
        var pending = new CompletableFuture<SendReceipt>();
        when(producer.sendAsync(any()))
                .thenAnswer(
                        call -> {
                            sends.add(call.getArgument(0));
                            return pending;
                        });
        try (var scheduler =
                        new RocketMqTurnScheduler(
                                ClientServiceProvider.loadService(),
                                null,
                                topology,
                                producer,
                                listener -> () -> {},
                                listener -> () -> {},
                                route -> listener -> () -> {},
                                new RocketMqTurnScheduler.Options(Duration.ofSeconds(1)));
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var first = api.createSession(new SessionKey("tenant", "first"), "agent").mainThread();
            var second =
                    api.createSession(new SessionKey("tenant", "second"), "agent").mainThread();
            first.submit("input", "prompt");
            var firstMessage = sends.poll(3, TimeUnit.SECONDS);
            assertTrue(firstMessage != null);
            second.submit("input", "prompt");
            var secondMessage = sends.poll(3, TimeUnit.SECONDS);
            assertTrue(secondMessage != null);
            assertTrue(firstMessage.getLiteTopic().isEmpty());
            assertTrue(secondMessage.getLiteTopic().isEmpty());
            assertFalse(firstMessage.getKeys().equals(secondMessage.getKeys()));
            assertFalse(pending.isDone());
            pending.complete(null);
        }
    }

    @Test
    void reservedHandoffDoesNotWaitForAnotherThreadsReservation() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var backend = mock(SessionBackend.class);
        var reserveEntered = new CountDownLatch(1);
        var releaseReserve = new CountDownLatch(1);
        var recovering = testDispatch(1);
        var normal = testDispatch(2);
        when(backend.reserveDispatch(eq(recovering), any(), eq(0L)))
                .thenAnswer(
                        ignored -> {
                            reserveEntered.countDown();
                            assertTrue(releaseReserve.await(10, TimeUnit.SECONDS));
                            return System.currentTimeMillis() + 5000;
                        });
        try (var scheduler =
                transport(
                        topology,
                        sent,
                        new ConcurrentHashMap<>(),
                        new RocketMqTurnScheduler.Options(Duration.ofSeconds(1)),
                        message -> true)) {
            try {
                scheduler.changed(
                        backend, recovering.thread(), new DispatchSchedule(recovering, 0));
                assertTrue(reserveEntered.await(5, TimeUnit.SECONDS));
                scheduler.handedOff(backend, normal.thread(), new DispatchSchedule(normal, 0));
                assertTrue(awaitDispatch(sent, topology, normal.id()));
                assertEquals(1, releaseReserve.getCount());
                verify(backend, never()).reserveDispatch(eq(normal), any(), eq(0L));
            } finally {
                releaseReserve.countDown();
            }
            assertTrue(awaitDispatch(sent, topology, recovering.id()));
        }
    }

    @Test
    void confirmedTurnRetriesOnlyItsReceiptAndAnIndependentConfirmationCanFinish()
            throws Exception {
        var topology = RocketMqTopology.turns("receipts");
        var backend = mock(SessionBackend.class);
        var first = testDispatch(1);
        var other = testDispatch(2);
        var failed = new CountDownLatch(1);
        var permitRetry = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        var independent = new CountDownLatch(1);
        var sends = new AtomicInteger();
        doAnswer(
                        call -> {
                            if (permitRetry.getCount() > 0) {
                                failed.countDown();
                                throw new DurableException(
                                        DurableException.Code.UNAVAILABLE,
                                        "Injected write failure");
                            }
                            committed.countDown();
                            return null;
                        })
                .when(backend)
                .confirmDispatch(first);
        doAnswer(
                        call -> {
                            independent.countDown();
                            return null;
                        })
                .when(backend)
                .confirmDispatch(other);
        var producer = mock(Producer.class);
        when(producer.sendAsync(any()))
                .thenAnswer(
                        call -> {
                            sends.incrementAndGet();
                            return CompletableFuture.completedFuture(null);
                        });
        try (var scheduler =
                new RocketMqTurnScheduler(
                        ClientServiceProvider.loadService(),
                        null,
                        topology,
                        producer,
                        listener -> () -> {},
                        listener -> () -> {},
                        route -> listener -> () -> {},
                        new RocketMqTurnScheduler.Options(
                                Duration.ofHours(1), Duration.ofMillis(100), 32, 32))) {
            scheduler.handedOff(backend, first.thread(), new DispatchSchedule(first, 0));
            assertTrue(failed.await(5, TimeUnit.SECONDS));
            scheduler.handedOff(backend, other.thread(), new DispatchSchedule(other, 0));
            assertTrue(independent.await(5, TimeUnit.SECONDS));
            permitRetry.countDown();
            assertTrue(committed.await(5, TimeUnit.SECONDS));
            assertEquals(2, sends.get());
        } finally {
            permitRetry.countDown();
        }
    }

    @Test
    void aDispatchWaitsForSendCreditInsteadOfBeingDroppedUntilRepair() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var first = new CompletableFuture<SendReceipt>();
        var others = new CompletableFuture<SendReceipt>();
        var producer = mock(Producer.class);
        var backend = mock(SessionBackend.class);
        int sendCredits = 256;
        var target = testDispatch(sendCredits);
        var renewed = new CountDownLatch(1);
        when(backend.reserveDispatch(eq(target), any(), anyLong()))
                .thenAnswer(
                        call -> {
                            renewed.countDown();
                            return System.currentTimeMillis() + 600;
                        });
        when(producer.sendAsync(any()))
                .thenAnswer(
                        invocation -> {
                            Message message = invocation.getArgument(0);
                            sent.add(message);
                            return message.getKeys().contains(testDispatch(0).id())
                                    ? first
                                    : others;
                        });
        try (var scheduler =
                new RocketMqTurnScheduler(
                        ClientServiceProvider.loadService(),
                        null,
                        topology,
                        producer,
                        listener -> () -> {},
                        listener -> () -> {},
                        route -> listener -> () -> {},
                        new RocketMqTurnScheduler.Options(
                                Duration.ofHours(1), Duration.ofMillis(600), 32, 32))) {
            for (int index = 0; index <= sendCredits; index++) {
                var dispatch = testDispatch(index);
                scheduler.handedOff(
                        backend,
                        dispatch.thread(),
                        new DispatchSchedule(
                                dispatch,
                                0,
                                dispatch.equals(target) ? System.currentTimeMillis() + 600 : 0));
            }
            for (int index = 0; index < sendCredits; index++) {
                var message = sent.poll(5, TimeUnit.SECONDS);
                assertTrue(message != null && message.getKeys().contains(testDispatch(index).id()));
            }
            // All 256 sends are in flight and one item is already queued. Fill the remaining FIFO.
            int overflow = sendCredits + 2048;
            for (int index = sendCredits + 1; index < overflow; index++) {
                var dispatch = testDispatch(index);
                scheduler.handedOff(backend, dispatch.thread(), new DispatchSchedule(dispatch, 0));
            }
            var last = testDispatch(overflow);
            var entered = new CountDownLatch(1);
            var waiting =
                    CompletableFuture.runAsync(
                            () -> {
                                entered.countDown();
                                scheduler.handedOff(
                                        backend, last.thread(), new DispatchSchedule(last, 0));
                            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiting.get(100, TimeUnit.MILLISECONDS));
            assertTrue(renewed.await(5, TimeUnit.SECONDS));
            first.complete(null);
            waiting.get(5, TimeUnit.SECONDS);
            assertTrue(awaitDispatch(sent, topology, testDispatch(sendCredits).id()));
            others.complete(null);
            assertTrue(awaitDispatch(sent, topology, last.id()));
        }
    }

    private static TurnDispatch testDispatch(int index) {
        return new TurnDispatch(
                TurnDispatch.VERSION,
                new ThreadKey(new SessionKey("tenant", "session-" + index), "main"),
                new ThreadBinding("agent", "v1", "1"),
                "turn-" + index,
                1,
                0,
                TurnDispatch.Reason.NEXT_HEAD);
    }

    private static boolean awaitDispatch(
            LinkedBlockingQueue<Message> sent, RocketMqTopology.Turn topology, String key)
            throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Message message;
        while ((message = sent.poll(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS))
                != null) {
            if (topology.dispatch().equals(message.getTopic()) && message.getKeys().contains(key))
                return true;
        }
        return false;
    }

    @Test
    void dispatchAndItsRepairContinueWhileAThreadHintIsBlocked() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstAttempt = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var received = new LinkedBlockingQueue<TurnDispatch>();
        var options =
                new RocketMqTurnScheduler.Options(
                        Duration.ofMillis(30), Duration.ofSeconds(4), 32, 32);
        try (var scheduler =
                        transport(
                                topology,
                                new LinkedBlockingQueue<>(),
                                new ConcurrentHashMap<>(),
                                options,
                                message -> {
                                    if (topology.signal().equals(message.getTopic())) {
                                        blocked.countDown();
                                        try {
                                            return release.await(10, TimeUnit.SECONDS);
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            return false;
                                        }
                                    }
                                    if (!topology.dispatch().equals(message.getTopic()))
                                        return true;
                                    if (attempts.incrementAndGet() > 1) return true;
                                    firstAttempt.countDown();
                                    throw new IllegalStateException("Broker send unconfirmed");
                                });
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread = api.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(received.offer(dispatch)),
                    signal -> {});
            scheduler.changed(backend, thread.key());
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            var turn = thread.submit("request", "prompt");
            assertTrue(firstAttempt.await(2, TimeUnit.SECONDS), "Initial send must beat repair");
            var dispatch = received.poll(7, TimeUnit.SECONDS);
            assertTrue(dispatch != null, "The lost first delivery must be repaired");
            assertEquals(turn.turnId(), dispatch.turnId());
            assertTrue(attempts.get() >= 2);
            assertEquals(1, release.getCount(), "The hint was still blocked during repair");
            assertTrue(backend.claim(dispatch, "owner", Duration.ofSeconds(10)).isPresent());
        } finally {
            release.countDown();
        }
    }

    @Test
    void acknowledgesCommittedClaimBeforeRecoveryAndKeepsThreadFifo() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var recovering = new CountDownLatch(1);
        var loadFrame = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var adapter =
                new HarnessAdapter() {
                    @Override
                    public Capabilities capabilities() {
                        return new Capabilities(
                                "1",
                                RecoveryBoundary.CHECKPOINT,
                                EventDelivery.COMPLETED,
                                false,
                                List.of("text"));
                    }

                    @Override
                    public void execute(HarnessContext context) throws InterruptedException {
                        started.countDown();
                        assertTrue(finish.await(8, TimeUnit.SECONDS));
                        var frame = context.frame();
                        context.commit(
                                new Commit(
                                        "finish",
                                        frame.turn().revision(),
                                        frame.checkpoint(),
                                        List.of(),
                                        List.of(),
                                        List.of(),
                                        List.of(),
                                        TurnStatus.SUCCEEDED,
                                        null,
                                        DurableJson.value("done"),
                                        null));
                    }
                };
        try (var scheduler =
                        transport(
                                topology,
                                sent,
                                listeners,
                                new RocketMqTurnScheduler.Options(
                                        Duration.ofSeconds(2), Duration.ofSeconds(5), 32, 32),
                                message -> !topology.dispatch().equals(message.getTopic()));
                var store = LocalBackend.open(directory).withWakeups(scheduler);
                var runtime =
                        DurableRuntime.builder()
                                .parallelism(1)
                                .backend(blockRecovery(store, recovering, loadFrame))
                                .harness("agent", "v1", adapter)
                                .build()) {
            runtime.start();
            var thread = runtime.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            var first = thread.submit("first", "first");
            var second = thread.submit("second", "second");
            var original = nextDispatch(sent, topology);
            var receipt =
                    CompletableFuture.supplyAsync(
                            () -> listeners.get(topology.dispatch()).consume(view(original)));
            assertTrue(recovering.await(5, TimeUnit.SECONDS));
            assertEquals(ConsumeResult.SUCCESS, receipt.get(2, TimeUnit.SECONDS));
            var duplicate =
                    CompletableFuture.supplyAsync(
                            () -> listeners.get(topology.dispatch()).consume(view(original)));
            long admittedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (runtime.schedulingStatistics().activeDispatchDuplicates() == 0
                    && System.nanoTime() < admittedBy) Thread.sleep(10);
            assertEquals(1, runtime.schedulingStatistics().activeDispatchDuplicates());
            assertEquals(ConsumeResult.SUCCESS, duplicate.get(2, TimeUnit.SECONDS));
            assertEquals(TurnStatus.RUNNING, first.status().status());
            assertEquals(TurnStatus.QUEUED, second.status().status());
            assertEquals(1L, started.getCount());
            loadFrame.countDown();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var independent =
                    runtime.createSession(new SessionKey("tenant", "other"), "agent")
                            .mainThread()
                            .submit("other", "other");
            var otherMessage = nextDispatch(sent, topology);
            var otherReceipt =
                    CompletableFuture.supplyAsync(
                            () -> listeners.get(topology.dispatch()).consume(view(otherMessage)));
            assertThrows(
                    TimeoutException.class, () -> otherReceipt.get(100, TimeUnit.MILLISECONDS));
            assertEquals(TurnStatus.QUEUED, independent.status().status());
            finish.countDown();
            assertEquals(ConsumeResult.SUCCESS, otherReceipt.get(5, TimeUnit.SECONDS));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    independent
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS)
                            .status());
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    first.await(Duration.ofSeconds(8))
                            .toCompletableFuture()
                            .get(8, TimeUnit.SECONDS)
                            .status());
            var next = nextDispatch(sent, topology);
            assertEquals(
                    ConsumeResult.SUCCESS, listeners.get(topology.dispatch()).consume(view(next)));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    second.await(Duration.ofSeconds(8))
                            .toCompletableFuture()
                            .get(8, TimeUnit.SECONDS)
                            .status());
            assertFalse(original.getKeys().equals(next.getKeys()));
            var claims = runtime.schedulingStatistics().claims().get(Source.MQ);
            assertEquals(3L, claims.outcomes().get(ClaimStatus.ACQUIRED));
            assertEquals(3, claims.discovery().count());
            assertEquals(
                    3, claims.discovery().bucketCounts().stream().mapToLong(Long::longValue).sum());
            assertTrue(runtime.drain(Duration.ofSeconds(5)));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (listeners.containsKey(topology.dispatch()) && System.nanoTime() < until)
                Thread.sleep(10);
            assertFalse(listeners.containsKey(topology.dispatch()));
            assertTrue(listeners.containsKey(topology.signal()));
        } finally {
            loadFrame.countDown();
            finish.countDown();
        }
    }

    private static SessionBackend blockRecovery(
            SessionBackend store, CountDownLatch recovering, CountDownLatch loadFrame) {
        var backend = mock(SessionBackend.class, delegatesTo(store));
        doAnswer(
                        call -> {
                            recovering.countDown();
                            assertTrue(loadFrame.await(5, TimeUnit.SECONDS));
                            return store.recover(call.getArgument(0));
                        })
                .when(backend)
                .recover(any());
        return backend;
    }

    @Test
    void remoteModelResultPublishesTheWaitingTurnBeforeRepair() throws Exception {
        var topology = RocketMqTopology.turns("models");
        var sent = new LinkedBlockingQueue<Message>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var dispatched = new LinkedBlockingQueue<TurnDispatch>();
        var options =
                new RocketMqTurnScheduler.Options(
                        Duration.ofMinutes(5), Duration.ofSeconds(10), 32, 32);
        try (var brain = transport(topology, sent, listeners, options);
                var publisher = transport(topology, sent, listeners, options);
                var backend = LocalBackend.open(directory).withWakeups(brain);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            brain.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(dispatched.offer(dispatch)),
                    signal -> {});
            var thread = api.createSession(new SessionKey("tenant", "model"), "agent").mainThread();
            var turn = thread.submit("request", "prompt");
            var owner =
                    backend.claim(
                                    dispatched.poll(5, TimeUnit.SECONDS),
                                    "brain",
                                    Duration.ofMinutes(1))
                            .orElseThrow();
            var key = new ModelExecutions.Key(thread.key(), turn.turnId(), "model-1");
            var storage = backend.localStorage().orElseThrow();
            var ledger =
                    new TransactionalModelExecutionStore(
                            storage.records(),
                            new ObjectModelOutputStore(storage.objects()),
                            publisher);
            var admission =
                    new TransactionalModelExecutionStore(
                            storage.records(),
                            new ObjectModelOutputStore(storage.objects()),
                            brain);
            var observedStore = mock(ModelExecutionStore.class, delegatesTo(ledger));
            var initialDiscovery = new CountDownLatch(1);
            when(observedStore.ready("reasoning", 16))
                    .thenAnswer(
                            ignored -> {
                                initialDiscovery.countDown();
                                return List.of();
                            });
            var called = new CountDownLatch(1);
            var response = new CompletableFuture<ChatResponse>();
            try (var worker =
                    new ModelWorker(
                            observedStore,
                            "reasoning",
                            request -> {
                                called.countDown();
                                return Mono.fromFuture(response).flux();
                            },
                            Duration.ofSeconds(30),
                            Duration.ofMinutes(5))) {
                worker.start();
                assertTrue(initialDiscovery.await(5, TimeUnit.SECONDS));
                var payload =
                        new QueuedModelRequest(
                                thread.key(),
                                turn.turnId(),
                                key.callId(),
                                "demo",
                                DurableJson.value(List.of()),
                                DurableJson.value(List.of()),
                                DurableJson.value(Map.of()),
                                null);
                admission.submit(
                        new ModelExecutions.Request(key, "reasoning", DurableJson.value(payload)));
                assertTrue(called.await(5, TimeUnit.SECONDS));
                backend.commit(
                        owner,
                        new Commit(
                                "wait",
                                0,
                                DurableJson.value(null),
                                List.of(),
                                List.of(),
                                List.of(),
                                List.of(),
                                TurnStatus.WAITING,
                                new WaitCondition(key.wakeKey(), 0),
                                null,
                                null));
                assertTrue(backend.dispatchSchedule(thread.key()).isEmpty());
                response.complete(
                        ChatResponse.builder()
                                .id("response")
                                .content(List.of(TextBlock.builder().text("done").build()))
                                .build());
                var next = dispatched.poll(5, TimeUnit.SECONDS);
                assertTrue(
                        next != null, "Model result must wake Brain before the next repair scan");
                assertEquals(turn.turnId(), next.turnId());
                assertTrue(
                        sent.stream()
                                .anyMatch(
                                        message ->
                                                message.getTag()
                                                        .filter("thread-ready"::equals)
                                                        .isPresent()));
                assertEquals(0, brain.statistics().repairPublications());
                verify(observedStore).ready("reasoning", 16);
                assertEquals(ModelExecutions.Status.SUCCEEDED, ledger.query(key).status());
            }
        }
    }

    @Test
    void cancellingQueuedToolsParksUntilTheLastResultWithoutRepairOrProviderQueries()
            throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var options =
                new RocketMqTurnScheduler.Options(
                        Duration.ofMinutes(5), Duration.ofSeconds(10), 32, 32);
        try (var scheduler = transport(topology, sent, new ConcurrentHashMap<>(), options);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var broker = new RocketMqExecutionTest.Broker();
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness("agent", "v1", twoToolAdapter("hands"))
                                .releaseDelay(Duration.ZERO)
                                .executor(
                                        "hands",
                                        RocketMqRemoteExecutor.builder()
                                                .clients(
                                                        RocketMqExecutionTest.FACTORY,
                                                        broker.producer,
                                                        broker.consumer(false))
                                                .pollInterval(Duration.ofMinutes(5))
                                                .build())
                                .build()) {
            runtime.start();
            var thread =
                    runtime.createSession(new SessionKey("tenant", "tools"), "agent").mainThread();
            var turn = thread.submit("request", "prompt");
            RocketMqExecutionTest.await(
                    () ->
                            broker.dispatches.size() == 2
                                    && backend.dispatchSchedule(thread.key()).isEmpty());
            var first = broker.dispatches.get(0).requests().get(0);
            var second = broker.dispatches.get(1).requests().get(0);
            backend.cancelActiveTurns(thread.key().session(), "stop", null);
            assertTrue(broker.controls.poll(5, TimeUnit.SECONDS) != null);
            assertTrue(broker.controls.poll(5, TimeUnit.SECONDS) != null);
            RocketMqExecutionTest.await(() -> backend.dispatchSchedule(thread.key()).isEmpty());
            assertEquals(TurnStatus.CANCELLING, turn.status().status());
            assertTrue(backend.claim(thread.key(), "poll", Duration.ofSeconds(1)).isEmpty());
            sendObservation(broker, first, 1, ExecutionResult.unknown("unconfirmed"));
            sendObservation(
                    broker,
                    second,
                    1,
                    new ExecutionResult(ExecutionState.CANCELLED, null, null, null));
            RocketMqExecutionTest.await(() -> broker.eventAcks.get() == 2);
            assertTrue(backend.dispatchSchedule(thread.key()).isEmpty());
            assertTrue(backend.claim(thread.key(), "poll", Duration.ofSeconds(1)).isEmpty());
            sendObservation(
                    broker,
                    first,
                    2,
                    new ExecutionResult(
                            ExecutionState.SUCCEEDED,
                            null,
                            DurableJson.value("already finished"),
                            null));
            assertEquals(
                    TurnStatus.CANCELLED,
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(6, TimeUnit.SECONDS)
                            .status());
            assertEquals(
                    ExecutionState.SUCCEEDED,
                    backend.execution(thread.key(), first.executionId()).result().state());
            assertTrue(broker.controls.isEmpty());
            assertEquals(0, scheduler.statistics().repairPublications());
        }
    }

    private static void sendObservation(
            RocketMqExecutionTest.Broker broker,
            ExecutionRequest request,
            long sequence,
            ExecutionResult result) {
        var batch =
                ExecutionUpdates.of(List.of(ExecutionMessages.event(request, sequence, result)));
        RocketMqLoop.send(
                RocketMqExecutionTest.FACTORY,
                broker.producer,
                RocketMqExecutionTest.TOPOLOGY.updates(),
                RocketMqLiteRouting.execution(request),
                batch.key(),
                batch,
                null);
    }

    @Test
    void retryPublishesWhenDueWithRepairScanAsleep() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var dispatched = new LinkedBlockingQueue<TurnDispatch>();
        var options =
                new RocketMqTurnScheduler.Options(
                        Duration.ofMinutes(5), Duration.ofSeconds(10), 32, 32);
        try (var scheduler = transport(topology, sent, new ConcurrentHashMap<>(), options);
                var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var api =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(dispatched.offer(dispatch)),
                    signal -> {});
            var thread = api.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            thread.submit("retry", "prompt");
            var first = dispatched.poll(5, TimeUnit.SECONDS);
            assertTrue(first != null);
            var lease = backend.claim(first, "runner:1", Duration.ofSeconds(20)).orElseThrow();

            backend.release(lease, Duration.ofMillis(300));

            var next = dispatched.poll(3, TimeUnit.SECONDS);
            assertTrue(next != null, "The deadline must publish before the repair scan");
            assertEquals(first.turnId(), next.turnId());
            assertTrue(next.generation() > first.generation());
            assertEquals(0, scheduler.statistics().repairPublications());
        }
    }

    @Test
    void apiHostRoutesCancellationToTheOwnerBeforeItsHeartbeat() throws Exception {
        cancellationReachesOwner(false);
    }

    @Test
    void missedOwnerNotificationIsRecoveredByHeartbeat() throws Exception {
        cancellationReachesOwner(true);
    }

    private void cancellationReachesOwner(boolean dropOwnerNotification) throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var invoking = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var adapter =
                new HarnessAdapter() {
                    @Override
                    public Capabilities capabilities() {
                        return new Capabilities(
                                "1",
                                RecoveryBoundary.CHECKPOINT,
                                EventDelivery.COMPLETED,
                                false,
                                List.of("text"));
                    }

                    @Override
                    public void execute(HarnessContext context) throws InterruptedException {
                        invoking.countDown();
                        try {
                            Thread.sleep(60_000);
                        } catch (InterruptedException cancelled) {
                            interrupted.countDown();
                            throw cancelled;
                        }
                    }
                };
        try (var brain = transport(topology, sent, listeners);
                var publisher = transport(topology, sent, listeners);
                var backend = LocalBackend.open(directory);
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend.withWakeups(brain))
                                .leaseDuration(
                                        dropOwnerNotification
                                                ? Duration.ofSeconds(6)
                                                : Duration.ofMinutes(1))
                                .harness("agent", "v1", adapter)
                                .build();
                var api =
                        DurableRuntime.builder()
                                .backend(backend.withWakeups(publisher))
                                .definition("agent", "v1", "1")
                                .build()) {
            runtime.start();
            var key = new SessionKey("tenant", "s");
            var turn = api.createSession(key, "agent").mainThread().submit("run", "prompt");
            assertTrue(invoking.await(5, TimeUnit.SECONDS));
            if (dropOwnerNotification) {
                listeners
                        .keySet()
                        .removeIf(
                                keyName ->
                                        !keyName.equals(topology.dispatch())
                                                && !keyName.equals(topology.signal()));
            }
            turn.cancel("cancel");

            assertTrue(interrupted.await(dropOwnerNotification ? 8 : 3, TimeUnit.SECONDS));
            var message =
                    sent.stream()
                            .filter(item -> topology.ownerSignal().equals(item.getTopic()))
                            .findFirst()
                            .orElseThrow();
            var signal =
                    DurableJson.convert(
                            DurableJson.parse(
                                    StandardCharsets.UTF_8.decode(message.getBody()).toString()),
                            TurnSignal.class);
            assertEquals(turn.turnId(), signal.turnId());
            assertTrue(signal.cancellationRequested());
            assertEquals(TurnStatus.CANCELLING, signal.status());
            assertTrue(signal.sequence() > 0);
            assertEquals(
                    RocketMqLiteRouting.owner(signal.runnerId()),
                    message.getLiteTopic().orElseThrow());
            assertEquals(
                    TurnStatus.CANCELLED,
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS)
                            .status());
        }
    }

    @Test
    void repairCountsConfirmedDispatchForWorkWithoutWakeups() throws Exception {
        var topology = RocketMqTopology.turns("durable");
        var sent = new LinkedBlockingQueue<Message>();
        try (var scheduler = transport(topology, sent);
                var backend = LocalBackend.open(directory);
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            var thread = runtime.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            var turn = thread.submit("request", "prompt");
            var dispatched = new LinkedBlockingQueue<TurnDispatch>();
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(dispatched.offer(dispatch)),
                    signal -> {});
            var work = dispatched.poll(8, TimeUnit.SECONDS);
            assertTrue(work != null, "repair did not publish the pending dispatch");
            assertEquals(turn.turnId(), work.turnId());
            // The message callback can run before the producer receives the send response.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (scheduler.statistics().repairPublications() == 0 && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertEquals(1, scheduler.statistics().repairPublications());
            assertTrue(backend.pendingDispatches(10).isEmpty());
            assertTrue(backend.dispatchSchedule(thread.key()).isEmpty());
            assertFalse(backend.reserveDispatch(work, Duration.ofSeconds(1)));
            assertTrue(scheduler.statistics().repairScans() >= 1);
            assertEquals(0, scheduler.statistics().failedPublications());
        }
    }

    @Test
    void childResultRoutesToTheParentAndRecoversWhenTheHintIsDropped() throws Exception {
        childResultDelivery(false, false);
        childResultDelivery(true, false);
    }

    @Test
    void cancellingAnUnclaimedChildDeliversItsTerminalResultWithoutRepair() throws Exception {
        childResultDelivery(false, true);
    }

    private void childResultDelivery(boolean dropHint, boolean cancel) throws Exception {
        var topology = RocketMqTopology.turns("result");
        var sent = new LinkedBlockingQueue<Message>();
        var dispatched = new LinkedBlockingQueue<TurnDispatch>();
        var listeners = new ConcurrentHashMap<String, MessageListener>();
        var options =
                new RocketMqTurnScheduler.Options(
                        dropHint ? Duration.ofMillis(200) : Duration.ofSeconds(30),
                        Duration.ofMillis(800),
                        32,
                        32);
        try (var scheduler = transport(topology, sent, listeners, options);
                var backend =
                        LocalBackend.open(directory.resolve("child-" + dropHint + "-" + cancel))
                                .withWakeups(scheduler);
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .definition("agent", "v1", "1")
                                .build()) {
            scheduler.start(
                    backend,
                    "runner",
                    dispatch -> CompletableFuture.completedFuture(dispatched.offer(dispatch)),
                    signal -> {});
            var thread = runtime.createSession(new SessionKey("tenant", "s"), "agent").mainThread();
            thread.submit("request", "prompt");
            var owner = backend.claim(thread.key(), "parent", Duration.ofMinutes(1)).orElseThrow();
            var call = new ToolCall("child-call", "delegate", "child", DurableJson.value(Map.of()));
            backend.commit(
                    owner,
                    new Commit(
                            "intent",
                            backend.frame(owner).turn().revision(),
                            DurableJson.value(null),
                            List.of(call),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null));
            var request = backend.frame(owner).tools().get(0).request();
            backend.beginDispatch(owner, request.executionId());
            var executor = new DelegationExecutor(backend, "child", "v1", "1");
            var launched = executor.startExecution(request);
            var child = DelegationExecutor.childThread(request);
            backend.release(owner, Duration.ZERO);
            assertTrue(backend.claim(thread.key(), "poll", Duration.ofMinutes(1)).isEmpty());
            RocketMqExecutionTest.await(
                    () -> dispatched.stream().anyMatch(d -> child.equals(d.thread())));
            if (cancel) {
                backend.cancel(thread.key(), owner.turnId(), "stop");
                var stopping =
                        backend.claim(thread.key(), "stop", Duration.ofSeconds(30)).orElseThrow();
                executor.cancel(request, launched.handle());
                backend.release(stopping, Duration.ZERO);
                assertEquals(TurnStatus.CANCELLED, backend.turn(child, launched.handle()).status());
                RocketMqExecutionTest.await(
                        () ->
                                backend.execution(thread.key(), request.executionId())
                                                .result()
                                                .state()
                                        == ExecutionState.CANCELLED);
                assertTrue(
                        backend.claim(thread.key(), "settle", Duration.ofSeconds(30)).isPresent());
                return;
            }
            var lease = backend.claim(child, "child", Duration.ofMinutes(1)).orElseThrow();
            if (dropHint) assertTrue(listeners.remove(topology.signal()) != null);
            backend.commit(
                    lease,
                    new Commit(
                            "result",
                            backend.frame(lease).turn().revision(),
                            DurableJson.value(null),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.SUCCEEDED,
                            null,
                            DurableJson.value("complete"),
                            null));

            Message hint = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (hint == null && System.nanoTime() < deadline) {
                var candidate = sent.poll(100, TimeUnit.MILLISECONDS);
                if (candidate != null && candidate.getTag().orElse("").equals("thread-result"))
                    hint = candidate;
            }
            assertTrue(hint != null, "child result hint was not sent");
            assertEquals(topology.signal(), hint.getTopic());
            assertEquals(
                    RocketMqLiteRouting.thread(thread.key()), hint.getLiteTopic().orElseThrow());
            assertEquals(List.of(launched.handle()), List.copyOf(hint.getKeys()));
            while (backend.execution(thread.key(), request.executionId()).result().state()
                            != ExecutionState.SUCCEEDED
                    && System.nanoTime() < deadline) Thread.sleep(10);
            var successor =
                    backend.claim(thread.key(), "successor", Duration.ofMinutes(1)).orElseThrow();
            assertEquals(
                    ExecutionState.SUCCEEDED,
                    backend.frame(successor).tools().get(0).result().state());
            assertEquals("complete", executor.query(request, launched.handle()).result().asText());
            assertEquals(
                    1,
                    backend.events(thread.key(), null, 100).events().stream()
                            .filter(event -> event.type().equals("tool.result.accepted"))
                            .count());
        }
    }

    private static RocketMqTurnScheduler transport(
            RocketMqTopology.Turn topology, LinkedBlockingQueue<Message> sent) throws Exception {
        return transport(topology, sent, new ConcurrentHashMap<>());
    }

    private static RocketMqTurnScheduler transport(
            RocketMqTopology.Turn topology,
            LinkedBlockingQueue<Message> sent,
            Map<String, MessageListener> listeners)
            throws Exception {
        return transport(
                topology,
                sent,
                listeners,
                new RocketMqTurnScheduler.Options(
                        Duration.ofSeconds(2), Duration.ofSeconds(5), 32, 32));
    }

    private static RocketMqTurnScheduler transport(
            RocketMqTopology.Turn topology,
            LinkedBlockingQueue<Message> sent,
            Map<String, MessageListener> listeners,
            RocketMqTurnScheduler.Options options)
            throws Exception {
        return transport(topology, sent, listeners, options, message -> true);
    }

    private static RocketMqTurnScheduler transport(
            RocketMqTopology.Turn topology,
            LinkedBlockingQueue<Message> sent,
            Map<String, MessageListener> listeners,
            RocketMqTurnScheduler.Options options,
            Predicate<Message> deliver)
            throws Exception {
        var producer = mock(Producer.class);
        when(producer.send(any()))
                .thenAnswer(
                        call -> {
                            Message message = call.getArgument(0);
                            sent.add(message);
                            if (!deliver.test(message)) return null;
                            String destination =
                                    message.getTopic().equals(topology.ownerSignal())
                                            ? message.getLiteTopic().orElseThrow()
                                            : message.getTopic();
                            var listener = listeners.get(destination);
                            if (listener != null)
                                CompletableFuture.runAsync(() -> listener.consume(view(message)));
                            return null;
                        });
        when(producer.sendAsync(any()))
                .thenAnswer(
                        call -> {
                            producer.send(call.getArgument(0));
                            return CompletableFuture.completedFuture(null);
                        });
        return new RocketMqTurnScheduler(
                ClientServiceProvider.loadService(),
                null,
                topology,
                producer,
                listener -> bind(listeners, topology.dispatch(), listener),
                listener -> bind(listeners, topology.signal(), listener),
                route -> listener -> bind(listeners, route, listener),
                options);
    }

    private static MessageView view(Message message) {
        var view = mock(MessageView.class);
        when(view.getTopic()).thenReturn(message.getTopic());
        when(view.getLiteTopic()).thenReturn(message.getLiteTopic());
        when(view.getKeys()).thenReturn(message.getKeys());
        when(view.getBody()).thenReturn(message.getBody());
        when(view.getTag()).thenReturn(message.getTag());
        return view;
    }

    private static AutoCloseable bind(
            Map<String, MessageListener> listeners, String topic, MessageListener listener) {
        listeners.put(topic, listener);
        return () -> listeners.remove(topic, listener);
    }
}
