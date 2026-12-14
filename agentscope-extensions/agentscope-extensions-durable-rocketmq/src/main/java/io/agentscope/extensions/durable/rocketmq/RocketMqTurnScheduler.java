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
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ModelExecutionStore;
import io.agentscope.durable.ModelExecutions.Key;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.DispatchSchedule;
import io.agentscope.durable.SessionBackend.ThreadResultDelivery;
import io.agentscope.durable.TurnDispatch;
import io.agentscope.durable.TurnScheduler;
import io.agentscope.durable.TurnSignal;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.rocketmq.RocketMqLoop.Subscription;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timestamp;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;

/** Thread-scoped notifications, owner signals and replayable dispatch over RocketMQ LiteTopics. */
public final class RocketMqTurnScheduler
        implements TurnScheduler, ModelExecutionStore.Notifications, AutoCloseable {
    private static final String THREAD_RESULT = "thread-result";
    private static final String MODEL_READY = "model-ready";
    private static final String THREAD_READY = "thread-ready";
    private static final int MAX_DEADLINES = 8192;
    private static final int MAX_IN_FLIGHT_DISPATCHES = 256;
    private static final int MAX_QUEUED_PUBLICATIONS = 2048;
    private static final Options DEFAULT_OPTIONS = new Options(Duration.ofSeconds(1));

    private final RocketMqTopology.Turn topology;
    private final ClientServiceProvider provider;
    private final ClientConfiguration configuration;
    private final Subscription dispatchSubscription;
    private final Subscription signalSubscription;
    private final Function<String, Subscription> ownerSubscription;
    private final Options options;
    private final Set<TurnDispatch> publications = ConcurrentHashMap.newKeySet();
    private final Wakeups local = Wakeups.local();
    private final Set<ThreadKey> pendingSignals = ConcurrentHashMap.newKeySet();
    private final boolean ownsProducer;
    private final LongAdder repairScans = new LongAdder();
    private final LongAdder emptyRepairScans = new LongAdder();
    private final LongAdder failedRepairScans = new LongAdder();
    private final LongAdder repairPublications = new LongAdder();
    private final LongAdder suppressedPublications = new LongAdder();
    private final LongAdder failedPublications = new LongAdder();
    private final PublicationCapacity threadNotices =
            new PublicationCapacity(MAX_IN_FLIGHT_DISPATCHES);
    private final PublicationCapacity ownerSignals =
            new PublicationCapacity(MAX_IN_FLIGHT_DISPATCHES);
    private final Semaphore dispatchSends = new Semaphore(MAX_IN_FLIGHT_DISPATCHES);
    private final ArrayBlockingQueue<Runnable> pendingPublications =
            new ArrayBlockingQueue<>(MAX_QUEUED_PUBLICATIONS);
    private final PublicationCapacity queueSpace = new PublicationCapacity(MAX_QUEUED_PUBLICATIONS);
    private final Map<TurnDispatch, QueuedReservation> queuedReservations =
            new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor leaseRenewals =
            new ScheduledThreadPoolExecutor(
                    1,
                    task -> {
                        var thread = new Thread(task, "durable-turn-publication-renew");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final AtomicBoolean drainingPublications = new AtomicBoolean();
    private final Map<ThreadKey, DeadlineCheck> pendingDeadlines = new HashMap<>();
    private final ScheduledThreadPoolExecutor deadlines =
            new ScheduledThreadPoolExecutor(
                    1,
                    task -> {
                        var thread = new Thread(task, "durable-rocketmq-deadlines");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final ThreadPoolExecutor signals = publisher("durable-rocketmq-signals");
    private final PublicationReceipts dispatchConfirmations;
    private final ThreadPoolExecutor dispatchPublications =
            publisher("durable-rocketmq-publications");

    private static ThreadPoolExecutor publisher(String name) {
        return new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(MAX_QUEUED_PUBLICATIONS),
                task -> {
                    var thread = new Thread(task, name);
                    thread.setDaemon(true);
                    return thread;
                });
    }

    private volatile boolean closed;
    private boolean dispatchQuiesced;
    private Producer producer;
    private RocketMqLoop dispatchLoop;
    private RocketMqLoop signalLoop;
    private RocketMqLoop ownerLoop;

    @Name("io.agentscope.DurableMqTurnPublish")
    @Enabled(false)
    @StackTrace(false)
    private static final class TurnPublishEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(TurnPublishEvent.class);
        String turnId;
        long generation;
        String messageId;
        String origin;
        String outcome;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        long offeredAt;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        long sendAt;

        static TurnPublishEvent offer(TurnDispatch dispatch, String origin) {
            if (!TYPE.isEnabled()) return null;
            var event = new TurnPublishEvent();
            event.turnId = dispatch.turnId();
            event.generation = dispatch.generation();
            event.origin = origin;
            event.offeredAt = System.currentTimeMillis();
            return event;
        }

        void finish(String result) {
            outcome = result;
            commit();
        }
    }

    @Name("io.agentscope.DurableMqTurnReceive")
    @Enabled(false)
    @StackTrace(false)
    private static final class TurnReceiveEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(TurnReceiveEvent.class);
        String turnId;
        long generation;
        String messageId;

        static void received(TurnDispatch dispatch, String messageId) {
            var event = new TurnReceiveEvent();
            event.turnId = dispatch.turnId();
            event.generation = dispatch.generation();
            event.messageId = messageId;
            event.commit();
        }
    }

    private final class DeadlineCheck implements Runnable {
        private final SessionBackend backend;
        private final TurnDispatch dispatch;
        private final String origin;
        private ScheduledFuture<?> future;

        private DeadlineCheck(SessionBackend backend, TurnDispatch dispatch, String origin) {
            this.backend = backend;
            this.dispatch = dispatch;
            this.origin = origin;
        }

        @Override
        public void run() {
            synchronized (pendingDeadlines) {
                if (!pendingDeadlines.remove(dispatch.thread(), this)) return;
                pendingDeadlines.notifyAll();
            }
            try {
                publishIfDue(backend, dispatch, origin);
            } catch (RuntimeException error) {
                if (!closed) report(error);
            }
        }
    }

    /** Cumulative publication statistics for this scheduler instance. */
    public record Statistics(
            long repairScans,
            long emptyRepairScans,
            long failedRepairScans,
            long repairPublications,
            long suppressedPublications,
            long failedPublications) {}

    public Statistics statistics() {
        return new Statistics(
                repairScans.sum(),
                emptyRepairScans.sum(),
                failedRepairScans.sum(),
                repairPublications.sum(),
                suppressedPublications.sum(),
                failedPublications.sum());
    }

    /** Dispatch outbox intervals, consumer limits and the dispatch long-poll wait. */
    public record Options(
            Duration publicationRepairInterval,
            Duration republishAfter,
            int dispatchCacheSize,
            int signalCacheSize,
            Duration receiveWait) {
        /** Uses the default publication intervals and consumer limits with a custom receive wait. */
        public Options(Duration receiveWait) {
            this(receiveWait, 64);
        }

        /** Zero uses the default transport limit with unbounded runtime execution slots. */
        public Options(Duration receiveWait, int dispatchCapacity) {
            this(Duration.ofSeconds(2), Duration.ofSeconds(5), dispatchCapacity, 64, receiveWait);
        }

        public Options(
                Duration publicationRepairInterval,
                Duration republishAfter,
                int dispatchCacheSize,
                int signalCacheSize) {
            this(
                    publicationRepairInterval,
                    republishAfter,
                    dispatchCacheSize,
                    signalCacheSize,
                    Duration.ofSeconds(1));
        }

        public Options {
            if (publicationRepairInterval.toMillis() < 1 || republishAfter.toMillis() < 1)
                throw new IllegalArgumentException("Turn publication intervals must be positive");
            if (dispatchCacheSize < 0 || signalCacheSize < 1 || signalCacheSize > 1024)
                throw new IllegalArgumentException(
                        "Dispatch capacity must be nonnegative; signal cache size must be 1..1024");
            if (receiveWait == null || receiveWait.compareTo(Duration.ofMillis(1)) < 0)
                throw new IllegalArgumentException("Dispatch receive wait must be at least 1 ms");
        }
    }

    public static RocketMqTurnScheduler create(
            ClientConfiguration configuration, String namespace) {
        return create(configuration, namespace, DEFAULT_OPTIONS);
    }

    public static RocketMqTurnScheduler create(
            ClientConfiguration configuration, String namespace, Options options) {
        var provider = ClientServiceProvider.loadService();
        var topology = RocketMqTopology.turns(namespace);
        var dispatch =
                RocketMqStageConsumer.subscription(
                        provider,
                        configuration,
                        topology.dispatch(),
                        topology.runnerGroup(),
                        options.dispatchCacheSize(),
                        dispatchCapacity(options),
                        options.receiveWait());
        return new RocketMqTurnScheduler(
                provider,
                configuration,
                topology,
                null,
                dispatch,
                RocketMqLoop.subscription(
                        provider,
                        configuration,
                        topology.signal(),
                        topology.signalGroup(),
                        options.signalCacheSize()),
                route ->
                        RocketMqLoop.subscription(
                                provider,
                                configuration,
                                topology.ownerSignal(),
                                topology.ownerGroup(),
                                options.signalCacheSize(),
                                route),
                options);
    }

    private static int dispatchCapacity(Options options) {
        return options.dispatchCacheSize() == 0
                ? DEFAULT_OPTIONS.dispatchCacheSize()
                : Math.min(options.dispatchCacheSize(), 1024);
    }

    RocketMqTurnScheduler(
            ClientServiceProvider provider,
            ClientConfiguration configuration,
            RocketMqTopology.Turn topology,
            Producer producer,
            Subscription dispatchSubscription,
            Subscription signalSubscription,
            Function<String, Subscription> ownerSubscription,
            Options options) {
        this.provider = provider;
        this.configuration = configuration;
        this.topology = topology;
        this.producer = producer;
        ownsProducer = producer == null;
        this.dispatchSubscription = dispatchSubscription;
        this.signalSubscription = signalSubscription;
        this.ownerSubscription = ownerSubscription;
        this.options = options;
        dispatchConfirmations =
                new PublicationReceipts(
                        "durable-rocketmq-dispatch-confirm", 1, options.republishAfter());
        deadlines.setRemoveOnCancelPolicy(true);
        long renewalMillis = Math.max(1, options.republishAfter().toMillis() / 4);
        leaseRenewals.scheduleWithFixedDelay(
                this::renewQueued, renewalMillis, renewalMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void publish(SessionKey key) {
        local.publish(key);
    }

    @Override
    public AutoCloseable subscribe(Consumer<SessionKey> listener) {
        return local.subscribe(listener);
    }

    @Override
    public void threadResultReady(ThreadResultDelivery delivery) {
        var route = RocketMqLiteRouting.thread(delivery.target());
        publishNotice(
                threadNotices,
                () ->
                        RocketMqLoop.sendAsync(
                                provider,
                                producer(),
                                topology.signal(),
                                route,
                                delivery.turnId(),
                                delivery,
                                null,
                                THREAD_RESULT));
    }

    private void deliverThreadResult(SessionBackend backend, ThreadResultDelivery delivery) {
        var schedule = backend.deliverThreadResult(delivery);
        if (backend.wakeups() != this) changed(backend, delivery.target(), schedule);
    }

    @Override
    public void modelSubmitted(String route, Key key) {
        // Model Workers share the explicit channel, using a disjoint scope from Brain owners.
        var target = RocketMqLiteRouting.model(route);
        publishNotice(
                ownerSignals,
                () ->
                        RocketMqLoop.sendAsync(
                                provider,
                                producer(),
                                topology.ownerSignal(),
                                target,
                                key.wakeKey(),
                                key,
                                null,
                                MODEL_READY));
    }

    @Override
    public AutoCloseable subscribeModels(
            RecordStore records, String route, Consumer<Key> listener) {
        var target = RocketMqLiteRouting.model(route);
        var loop =
                new RocketMqLoop(
                        provider,
                        producer(),
                        ownerSubscription.apply(target),
                        topology.ownerSignal(),
                        this::report,
                        null,
                        records);
        try {
            loop.start(
                    (payload, message) -> {
                        if (message.getTag().filter(MODEL_READY::equals).isEmpty())
                            throw new IllegalArgumentException("Expected a model request hint");
                        var key = DurableJson.convert(payload, Key.class);
                        RocketMqLiteRouting.require(message, target, key.wakeKey());
                        listener.accept(key);
                    },
                    null,
                    options.publicationRepairInterval());
            return loop;
        } catch (RuntimeException failure) {
            loop.close();
            throw failure;
        }
    }

    @Override
    public void publish(ThreadKey key) {
        // A standalone model ledger has no SessionBackend with which to reserve a dispatch.
        // Send the exact Thread to a Brain instead of waiting for its next repair sweep.
        local.publish(key.session());
        var route = RocketMqLiteRouting.thread(key);
        publishNotice(
                threadNotices,
                () ->
                        RocketMqLoop.sendAsync(
                                provider,
                                producer(),
                                topology.signal(),
                                route,
                                route,
                                key,
                                null,
                                THREAD_READY));
    }

    @Override
    public void changed(SessionBackend backend, ThreadKey key) {
        // Some mutations (e.g. child admission and bulk cancellation) return no schedule.
        // Only those paths need a targeted lookup. Normal commits supply their schedule.
        backend.dispatchSchedule(key).ifPresent(schedule -> publishSchedule(backend, schedule));
        notifyObservers(key);
    }

    private void notifyObservers(ThreadKey key) {
        local.publish(key.session());
        if (closed || !pendingSignals.add(key)) return;
        try {
            signals.execute(
                    () -> {
                        pendingSignals.remove(key);
                        try {
                            String route = RocketMqLiteRouting.thread(key);
                            RocketMqLoop.send(
                                    provider,
                                    producer(),
                                    topology.signal(),
                                    route,
                                    route,
                                    key,
                                    null);
                        } catch (RuntimeException error) {
                            if (!closed) report(error);
                        }
                    });
        } catch (RejectedExecutionException saturated) {
            pendingSignals.remove(key);
            if (!closed) report(saturated);
        }
    }

    @Override
    public void controlChanged(SessionBackend backend, ThreadKey key, String turnId) {
        var owner = backend.ownerSignal(key, turnId);
        if (owner.isPresent()) {
            publishControl(owner.get());
            notifyObservers(key);
        } else {
            changed(backend, key);
        }
    }

    @Override
    public void changed(SessionBackend backend, ThreadKey key, DispatchSchedule schedule) {
        if (schedule != null) publishSchedule(backend, schedule);
        notifyObservers(key);
    }

    @Override
    public void controlChanged(
            SessionBackend backend, TurnSignal signal, DispatchSchedule schedule) {
        publishControl(signal);
        changed(backend, signal.thread(), schedule);
    }

    private void publishControl(TurnSignal signal) {
        String route = RocketMqLiteRouting.owner(signal.runnerId());
        publishNotice(
                ownerSignals,
                () ->
                        RocketMqLoop.sendAsync(
                                provider,
                                producer(),
                                topology.ownerSignal(),
                                route,
                                route,
                                signal,
                                null));
    }

    private void publishNotice(
            PublicationCapacity capacity, Supplier<CompletionStage<SendReceipt>> send) {
        try (var permit = capacity.acquire()) {
            send.get()
                    .whenComplete(
                            (receipt, error) -> {
                                try {
                                    if (error != null && !closed) report(error);
                                } finally {
                                    capacity.complete();
                                }
                            });
            permit.transfer();
        }
    }

    @Override
    public synchronized AutoCloseable start(
            SessionBackend backend,
            String runnerId,
            Function<TurnDispatch, CompletionStage<Boolean>> advance,
            Consumer<TurnSignal> refresh) {
        if (dispatchLoop != null) throw new IllegalStateException("Turn scheduler already started");
        var records =
                backend.localStorage()
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Turn scheduler requires local durable storage"))
                        .records();
        var publisher = producer();
        var dispatches =
                new RocketMqLoop(
                        provider,
                        publisher,
                        dispatchSubscription,
                        topology.dispatch(),
                        this::report,
                        null,
                        records);
        var notifications =
                new RocketMqLoop(
                        provider,
                        publisher,
                        signalSubscription,
                        topology.signal(),
                        this::report,
                        null,
                        records);
        String ownerRoute = RocketMqLiteRouting.owner(runnerId);
        var directed =
                new RocketMqLoop(
                        provider,
                        publisher,
                        ownerSubscription.apply(ownerRoute),
                        topology.ownerSignal(),
                        this::report,
                        null,
                        records);
        dispatchLoop = dispatches;
        signalLoop = notifications;
        ownerLoop = directed;
        try {
            directed.start(
                    (payload, message) -> {
                        var signal = DurableJson.convert(payload, TurnSignal.class);
                        if (!runnerId.equals(signal.runnerId()))
                            throw new IllegalArgumentException(
                                    "Signal targets another Turn runner");
                        RocketMqLiteRouting.require(message, ownerRoute, ownerRoute);
                        refresh.accept(signal);
                    },
                    null,
                    options.publicationRepairInterval());
            dispatches.start(
                    (payload, message) -> {
                        var dispatch = DurableJson.convert(payload, TurnDispatch.class);
                        if (message.getLiteTopic().isPresent()
                                || !message.getKeys().contains(dispatch.id())) {
                            throw new IllegalArgumentException(
                                    "RocketMQ Turn dispatch routing differs from payload");
                        }
                        if (TurnReceiveEvent.TYPE.isEnabled())
                            TurnReceiveEvent.received(dispatch, message.getMessageId().toString());
                        if (!awaitStage(advance.apply(dispatch)))
                            throw new DurableException(
                                    DurableException.Code.UNAVAILABLE,
                                    "Turn phase requires another delivery");
                    },
                    null,
                    options.publicationRepairInterval());
            notifications.start(
                    (payload, message) -> {
                        if (message.getTag().filter(THREAD_RESULT::equals).isPresent()) {
                            var delivery = DurableJson.convert(payload, ThreadResultDelivery.class);
                            RocketMqLiteRouting.require(
                                    message,
                                    RocketMqLiteRouting.thread(delivery.target()),
                                    delivery.turnId());
                            deliverThreadResult(backend, delivery);
                            return;
                        }
                        var thread = DurableJson.convert(payload, ThreadKey.class);
                        String route = RocketMqLiteRouting.thread(thread);
                        RocketMqLiteRouting.require(message, route, route);
                        if (message.getTag().filter(THREAD_READY::equals).isPresent())
                            backend.dispatchSchedule(thread)
                                    .ifPresent(schedule -> publishSchedule(backend, schedule));
                        local.publish(thread.session());
                    },
                    () -> repair(backend),
                    options.publicationRepairInterval());
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
        return this;
    }

    @Override
    public Duration initialPublicationGrace() {
        return options.republishAfter();
    }

    @Override
    public void submitted(SessionBackend backend, ThreadKey thread, DispatchSchedule schedule) {
        publishReserved(backend, schedule, "submit");
        notifyObservers(thread);
    }

    @Override
    public void handedOff(SessionBackend backend, ThreadKey thread, DispatchSchedule schedule) {
        publishReserved(backend, schedule, "ready");
        notifyObservers(thread);
    }

    private void publishSchedule(SessionBackend backend, DispatchSchedule schedule) {
        scheduleCheck(backend, schedule);
    }

    private void publishReserved(SessionBackend backend, DispatchSchedule schedule, String origin) {
        var dispatch = schedule.dispatch();
        var timing = TurnPublishEvent.offer(dispatch, origin);
        if (addPublication(dispatch, timing))
            queueDispatch(backend, dispatch, schedule.reservedUntil(), false, timing);
    }

    private void publishIfDue(SessionBackend backend, TurnDispatch dispatch, String origin) {
        var timing = TurnPublishEvent.offer(dispatch, origin);
        if (!addPublication(dispatch, timing)) return;
        long until;
        try {
            until = backend.reserveDispatch(dispatch, options.republishAfter(), 0);
            if (until == 0) {
                suppressedPublications.increment();
                publications.remove(dispatch);
                if (timing != null) timing.finish("suppressed");
                return;
            }
        } catch (RuntimeException error) {
            publications.remove(dispatch);
            failedPublications.increment();
            if (timing != null) timing.finish("error");
            throw error;
        }
        queueDispatch(backend, dispatch, until, "repair".equals(origin), timing);
    }

    private boolean addPublication(TurnDispatch dispatch, TurnPublishEvent timing) {
        if (!closed && publications.add(dispatch)) return true;
        if (timing != null) timing.finish(closed ? "closed" : "coalesced");
        return false;
    }

    private void scheduleCheck(SessionBackend backend, DispatchSchedule schedule) {
        var dispatch = schedule.dispatch();
        long delayMillis = schedule.delayMillis();
        long due = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis);
        synchronized (pendingDeadlines) {
            var key = dispatch.thread();
            while (!closed) {
                var previous = pendingDeadlines.get(key);
                long remaining = Math.max(0, due - System.nanoTime());
                if (previous != null) {
                    if (previous.dispatch.generation() > dispatch.generation()) return;
                    if (previous.dispatch.equals(dispatch)
                            && previous.future.getDelay(TimeUnit.NANOSECONDS) <= remaining) return;
                    previous.future.cancel(false);
                } else if (pendingDeadlines.size() >= MAX_DEADLINES) {
                    if (remaining == 0) break;
                    // An active owner's expiry is already indexed. Healthy owners renew it.
                    if (schedule.leaseExpiry()) return;
                    try {
                        TimeUnit.NANOSECONDS.timedWait(pendingDeadlines, remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new DurableException(
                                DurableException.Code.UNAVAILABLE,
                                "Turn deadline admission interrupted",
                                interrupted);
                    }
                    continue;
                }
                var task =
                        new DeadlineCheck(
                                backend, dispatch, delayMillis > 0 ? "deadline" : "ready");
                task.future = deadlines.schedule(task, remaining, TimeUnit.NANOSECONDS);
                pendingDeadlines.put(key, task);
                return;
            }
        }
        // A due dispatch does not need a timer slot. The durable generation still fences it.
        if (!closed) publishIfDue(backend, dispatch, "ready");
    }

    private static boolean awaitStage(CompletionStage<Boolean> stage) {
        try {
            return stage.toCompletableFuture().get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException failed) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Turn phase failed", failed.getCause());
        }
    }

    private void repair(SessionBackend backend) {
        repairScans.increment();
        int limit = Math.min(dispatchCapacity(options), 100);
        for (var delivery : backend.pendingThreadResults(limit)) {
            try {
                deliverThreadResult(backend, delivery);
            } catch (RuntimeException error) {
                report(error);
            }
        }
        List<TurnDispatch> pending;
        try {
            pending = backend.pendingDispatches(limit);
        } catch (RuntimeException error) {
            failedRepairScans.increment();
            throw error;
        }
        if (pending.isEmpty()) emptyRepairScans.increment();
        for (var dispatch : pending) {
            try {
                publishIfDue(backend, dispatch, "repair");
            } catch (RuntimeException error) {
                report(error);
            }
        }
    }

    private final class QueuedReservation {
        final SessionBackend backend;
        final TurnDispatch dispatch;
        long until;
        long checked = System.nanoTime();

        QueuedReservation(SessionBackend backend, TurnDispatch dispatch, long until) {
            this.backend = backend;
            this.dispatch = dispatch;
            this.until = until;
        }

        synchronized boolean valid() {
            long now = System.nanoTime();
            if (until > 0 && now - checked >= options.republishAfter().toNanos() / 3) {
                until = backend.reserveDispatch(dispatch, options.republishAfter(), until);
                checked = now;
            }
            return until > 0;
        }
    }

    private void renewQueued() {
        queuedReservations.forEach(
                (dispatch, reservation) -> {
                    try {
                        if (!reservation.valid()) queuedReservations.remove(dispatch, reservation);
                    } catch (RuntimeException error) {
                        if (!closed) report(error);
                    }
                });
    }

    private void queueDispatch(
            SessionBackend backend,
            TurnDispatch dispatch,
            long until,
            boolean repair,
            TurnPublishEvent timing) {
        var reservation = new QueuedReservation(backend, dispatch, until);
        if (until > 0) queuedReservations.put(dispatch, reservation);
        boolean queued = false;
        try {
            queued =
                    queueSend(
                            () -> {
                                queuedReservations.remove(dispatch, reservation);
                                if (until > 0 && !reservation.valid())
                                    throw new DurableException(
                                            DurableException.Code.FENCED,
                                            "Turn publication taken over");
                                if (timing != null) timing.sendAt = System.currentTimeMillis();
                                return RocketMqLoop.sendAsync(
                                        provider,
                                        producer(),
                                        topology.dispatch(),
                                        null,
                                        dispatch.id(),
                                        dispatch,
                                        null);
                            },
                            (receipt, error) -> {
                                if (error == null && until > 0)
                                    queuedReservations.put(dispatch, reservation);
                                dispatchConfirmations.submit(
                                        () -> {
                                            if (error == null) backend.confirmDispatch(dispatch);
                                        },
                                        failure -> {
                                            try {
                                                queuedReservations.remove(dispatch, reservation);
                                                publications.remove(dispatch);
                                                var problem = failure == null ? error : failure;
                                                if (timing != null) {
                                                    if (receipt != null)
                                                        timing.messageId =
                                                                String.valueOf(
                                                                        receipt.getMessageId());
                                                    timing.finish(
                                                            problem == null
                                                                    ? "confirmed"
                                                                    : "error");
                                                }
                                                if (problem != null) {
                                                    failedPublications.increment();
                                                    if (!closed) report(problem);
                                                } else if (repair) repairPublications.increment();
                                            } finally {
                                                dispatchSends.release();
                                                drainWhenWritable();
                                            }
                                        },
                                        this::report);
                            });
        } finally {
            if (!queued) {
                queuedReservations.remove(dispatch, reservation);
                publications.remove(dispatch);
                if (!closed) failedPublications.increment();
                if (timing != null) timing.finish("closed");
            }
        }
    }

    private boolean queueSend(
            Supplier<CompletionStage<SendReceipt>> send, BiConsumer<SendReceipt, Throwable> done) {
        Runnable publication =
                () -> {
                    CompletionStage<SendReceipt> sending;
                    try {
                        sending = send.get();
                    } catch (RuntimeException error) {
                        done.accept(null, error);
                        return;
                    }
                    sending.whenComplete(done);
                };
        if (closed) return false;
        try (var permit = queueSpace.acquire()) {
            if (closed) return false;
            pendingPublications.add(publication);
            permit.transfer();
            drainWhenWritable();
            return true;
        }
    }

    private void drainWhenWritable() {
        if (closed
                || pendingPublications.isEmpty()
                || dispatchSends.availablePermits() == 0
                || !drainingPublications.compareAndSet(false, true)) return;
        try {
            dispatchPublications.execute(this::drainPublications);
        } catch (RejectedExecutionException stopped) {
            drainingPublications.set(false);
            if (!closed) report(stopped);
        }
    }

    private void drainPublications() {
        try {
            while (!closed && !pendingPublications.isEmpty() && dispatchSends.tryAcquire()) {
                var publication = pendingPublications.poll();
                if (publication == null) {
                    dispatchSends.release();
                    break;
                }
                queueSpace.complete();
                publication.run();
            }
        } finally {
            drainingPublications.set(false);
            // Observe offers or confirmations that raced with this drain stopping.
            drainWhenWritable();
        }
    }

    private synchronized Producer producer() {
        if (closed) throw new IllegalStateException("Turn scheduler closed");
        if (producer != null) return producer;
        try {
            producer =
                    provider.newProducerBuilder()
                            .setClientConfiguration(configuration)
                            .setTopics(
                                    topology.dispatch(), topology.signal(), topology.ownerSignal())
                            .build();
            return producer;
        } catch (Exception error) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE,
                    "Cannot create RocketMQ Turn publisher",
                    error);
        }
    }

    private void report(Throwable error) {
        System.getLogger(RocketMqTurnScheduler.class.getName())
                .log(System.Logger.Level.WARNING, "RocketMQ Turn scheduling failed", error);
    }

    @Override
    public synchronized void quiesce() {
        if (closed || dispatchQuiesced || dispatchLoop == null) return;
        dispatchQuiesced = true;
        dispatchLoop.quiesce();
        if (dispatchLoop.stopStageReceiver()) return;
        // Closing the SDK consumer can wait for its long poll. Keep the outbox and the
        // signal consumer available while the runtime drains its active invocations.
        var closer = new Thread(dispatchLoop::close, "durable-rocketmq-dispatch-drain");
        closer.setDaemon(true);
        closer.start();
    }

    @Override
    public void close() {
        Producer client;
        synchronized (this) {
            if (closed) return;
            closed = true;
            client = producer;
        }
        threadNotices.close();
        ownerSignals.close();
        queueSpace.close();
        leaseRenewals.shutdownNow();
        queuedReservations.clear();
        signals.shutdownNow();
        dispatchPublications.shutdownNow();
        dispatchConfirmations.close();
        pendingPublications.clear();
        publications.clear();
        pendingSignals.clear();
        synchronized (pendingDeadlines) {
            deadlines.shutdownNow();
            pendingDeadlines.clear();
            pendingDeadlines.notifyAll();
        }
        if (ownerLoop != null) ownerLoop.close();
        if (signalLoop != null) signalLoop.close();
        if (dispatchLoop != null) dispatchLoop.close();
        if (ownsProducer && client != null) {
            try {
                client.close();
            } catch (Exception error) {
                report(error);
            }
        }
    }
}
