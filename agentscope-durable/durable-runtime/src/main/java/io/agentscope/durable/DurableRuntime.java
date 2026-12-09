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
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.CheckpointCandidate;
import io.agentscope.durable.DurableTypes.CheckpointEligibility;
import io.agentscope.durable.DurableTypes.CheckpointRestore;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Failure;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPage;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.SessionBackend.ClaimOutcome;
import io.agentscope.durable.SessionBackend.ClaimStatus;
import io.agentscope.durable.TurnSchedulingStatistics.Source;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timestamp;

/**
 * Unified public API, assembly and lifecycle owner for durable work. Observers never own its
 * subscriptions. Database work, native execution and external I/O run on dedicated workers.
 */
public final class DurableRuntime implements AutoCloseable {
    private static final Duration DEFAULT_POLL = Duration.ofMillis(100);

    public record Registration(String harness, String definitionVersion, HarnessAdapter adapter) {
        public Registration {
            DurableJson.text(harness, "harness");
            DurableJson.text(definitionVersion, "definitionVersion");
            Objects.requireNonNull(adapter);
        }

        private String versionKey() {
            return DurableJson.hash(List.of(harness, definitionVersion));
        }

        private ThreadBinding binding() {
            return new ThreadBinding(
                    harness, definitionVersion, adapter.capabilities().stateVersion());
        }
    }

    /** Static Agent definitions are assembled against the configured backend at build time. */
    @FunctionalInterface
    public interface HarnessModule {
        HarnessBundle bind(SessionBackend backend, boolean allowCompletionWakeups);
    }

    /** One public root, its executable child definitions, and their executor routes. */
    public record HarnessBundle(
            Registration root, List<Registration> children, Map<String, Executor> executors) {
        public HarnessBundle {
            Objects.requireNonNull(root);
            children = List.copyOf(children);
            executors = Map.copyOf(executors);
        }
    }

    /** Collect one runtime's registrations in builder order, including backend-bound modules. */
    private static final class Registry {
        final Map<String, ThreadBinding> definitions = new LinkedHashMap<>();
        final Map<String, Registration> harnesses = new LinkedHashMap<>();
        final Map<String, Registration> versions = new LinkedHashMap<>();
        final Map<String, Executor> executors = new LinkedHashMap<>();

        private final Set<String> moduleVersions = new HashSet<>();
        private final Set<String> moduleRoutes = new HashSet<>();

        void register(Registration registration, boolean fromModule) {
            String key = registration.versionKey();
            if (moduleVersions.contains(key) || (fromModule && versions.containsKey(key)))
                throw new IllegalArgumentException(
                        "Duplicate Harness definition: "
                                + registration.harness()
                                + " "
                                + registration.definitionVersion());
            if (fromModule) moduleVersions.add(key);
            harnesses.put(registration.harness(), registration);
            versions.put(key, registration);
        }

        void executor(String route, Executor executor, boolean fromModule) {
            if (moduleRoutes.contains(route) || (fromModule && executors.containsKey(route)))
                throw new IllegalArgumentException("Duplicate executor route: " + route);
            if (fromModule) moduleRoutes.add(route);
            executors.put(route, executor);
        }

        void install(HarnessBundle bundle) {
            for (var child : bundle.children()) register(child, true);
            var root = bundle.root();
            register(root, true);
            definitions.put(root.harness(), root.binding());
            bundle.executors().forEach((route, executor) -> executor(route, executor, true));
        }
    }

    private final SessionBackend backend;
    private final Function<DurableProtocol.Request, JsonNode> transport;
    private final DurableOperations operations;
    private final Map<String, ThreadBinding> definitions;
    private final BiFunction<SessionKey, String, ThreadBinding> definitionResolver;
    private final Map<String, BiFunction<SessionBackend, CheckpointRestore, CommitReceipt>>
            restorers;
    private final Set<CompletableFuture<TurnView>> waits = ConcurrentHashMap.newKeySet();
    private final Map<String, Registration> harnesses;
    private final Map<String, Registration> versions;
    private final Map<String, Function<ThreadSpec, HarnessAdapter>> resolvers;
    private final Semaphore capacity;
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final Map<String, Executor> executors;
    private final Duration discoveryInterval;
    private final Duration releaseDelay;
    private final Duration observationInterval;
    private final Duration observationRetryInterval;
    private final Duration leaseDuration;
    private final int parallelism;
    private final BiConsumer<SessionKey, Throwable> errors;
    private final Function<ThreadKey, DurableSettings> settings;
    private final Predicate<Throwable> retryableFailure;
    private final LiveEvents liveEvents;
    private final boolean nativeReconciliation;
    private final String owner = UUID.randomUUID().toString();
    private static final int MAX_WAITING_DISPATCHES = 1024;
    private final Map<TurnDispatch, Active> waitingDispatches = new LinkedHashMap<>();
    private final ConcurrentHashMap<ThreadKey, Active> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ThreadKey, Throwable> failures = new ConcurrentHashMap<>();
    private final Set<SessionKey> pendingWakeups = ConcurrentHashMap.newKeySet();
    private final TurnSchedulingStatistics.Collector scheduling =
            new TurnSchedulingStatistics.Collector();
    private final Set<Thread> ownedThreads = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer =
            Executors.newScheduledThreadPool(2, r -> daemon(r, "durable-timer"));
    private final ScheduledThreadPoolExecutor heartbeats;
    private final ExecutorService workers;
    private final ScheduledThreadPoolExecutor observers;
    private final ScheduledThreadPoolExecutor awaitDeadlines;
    private final ExecutorService awaitCompletions;
    private final Set<SessionEventSubscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private AutoCloseable wakeupSubscription;

    @Name("io.agentscope.DurableTurnClaim")
    @Enabled(false)
    @StackTrace(false)
    private static final class TurnClaimEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(TurnClaimEvent.class);
        String turnId;
        long generation;
        long epoch;
        String source;
        String outcome = "ERROR";

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        long readyAt;

        static TurnClaimEvent start(TurnDispatch dispatch, Source source) {
            if (!TYPE.isEnabled()) return null;
            var event = new TurnClaimEvent();
            event.source = source.name();
            if (dispatch != null) {
                event.turnId = dispatch.turnId();
                event.generation = dispatch.generation();
            }
            event.begin();
            return event;
        }

        void finish(ClaimOutcome claim) {
            outcome = claim.status().name();
            if (claim.lease() != null) {
                turnId = claim.lease().turnId();
                epoch = claim.lease().epoch();
            }
            if (claim.position() != null && claim.discoveryDelayMillis() != null)
                readyAt = claim.position().now() - claim.discoveryDelayMillis();
            commit();
        }
    }

    @Name("io.agentscope.DurableFrameLoad")
    @Enabled(false)
    @StackTrace(false)
    private static final class FrameLoadEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(FrameLoadEvent.class);
        String turnId;
        boolean recovered;
    }

    private static final class Active {
        final AtomicBoolean stopped = new AtomicBoolean();
        final AtomicReference<TurnSignal> controlNotice = new AtomicReference<>();
        final AtomicReference<ObservedControl> controls = new AtomicReference<>();
        final TurnDispatch dispatch;
        final ThreadSpec definition;
        final CompletableFuture<Boolean> completion = new CompletableFuture<>();
        volatile Thread thread;
        volatile Lease lease;
        volatile boolean invoking;
        volatile Runnable localAbort;
        Active next;
        boolean wakeAgain;

        Active(TurnDispatch dispatch, ThreadSpec definition) {
            this.dispatch = dispatch;
            this.definition = definition;
        }
    }

    private record ObservedControl(LeaseControl state, long requestAt) {
        long now() {
            return state.now() + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestAt);
        }

        LeaseControl current(TurnSignal notice) {
            boolean newer = notice != null && notice.sequence() > state.sequence();
            return new LeaseControl(
                    newer ? notice.status() : state.status(),
                    newer ? notice.cancellationRequested() : state.cancellationRequested(),
                    newer ? notice.revision() : state.revision(),
                    state.expiresAt(),
                    now(),
                    newer ? notice.sequence() : state.sequence());
        }
    }

    private LeaseControl observeControl(Active invocation, Lease lease) {
        var current = invocation.controls.get();
        if (backend.wakeups() instanceof TurnScheduler
                && current != null
                && current.now() < current.state().expiresAt())
            return current.current(invocation.controlNotice.get());
        long startedAt = System.nanoTime();
        var fetched = backend.leaseControl(lease);
        updateControl(invocation, fetched, startedAt);
        return invocation.controls.get().current(invocation.controlNotice.get());
    }

    private static void updateControl(Active invocation, LeaseControl state, long startedAt) {
        invocation.controls.accumulateAndGet(
                new ObservedControl(state, startedAt),
                (old, fresh) ->
                        old == null
                                        || fresh.state().sequence() > old.state().sequence()
                                        || fresh.state().sequence() == old.state().sequence()
                                                && fresh.state().now() >= old.state().now()
                                ? fresh
                                : old);
    }

    private DurableRuntime(Builder b) {
        if ((b.backend == null) == (b.transport == null))
            throw new IllegalArgumentException(
                    "Configure exactly one Backend or public operation transport");
        if (b.transport != null
                && (!b.registrations.isEmpty()
                        || !b.resolvers.isEmpty()
                        || b.definitionResolver != null
                        || !b.restorers.isEmpty()))
            throw new IllegalArgumentException(
                    "Remote public access cannot configure local execution or definitions");
        backend = b.backend;
        transport = b.transport;
        operations = backend == null ? null : new DurableOperations(this, backend);
        var registry = new Registry();
        b.registrations.forEach(add -> add.accept(registry));
        definitions = Map.copyOf(registry.definitions);
        definitionResolver = b.definitionResolver;
        restorers = Map.copyOf(b.restorers);
        harnesses = Map.copyOf(registry.harnesses);
        versions = Map.copyOf(registry.versions);
        resolvers = Map.copyOf(b.resolvers);
        capacity = new Semaphore(b.parallelism == 0 ? Integer.MAX_VALUE : b.parallelism);
        discoveryInterval = Objects.requireNonNullElse(b.pollInterval, DEFAULT_POLL);
        releaseDelay = Objects.requireNonNullElse(b.releaseDelay, discoveryInterval);
        observationInterval =
                b.observationInterval != null
                        ? b.observationInterval
                        : b.pollInterval != null
                                ? b.pollInterval
                                : backend != null && backend.wakeups().hasNotifications()
                                        ? Duration.ofSeconds(2)
                                        : DEFAULT_POLL;
        observationRetryInterval =
                Objects.requireNonNullElse(b.observationRetryInterval, discoveryInterval);
        leaseDuration = b.leaseDuration;
        parallelism = b.parallelism;
        errors = b.errors;
        settings = b.settings;
        retryableFailure = b.retryableFailure;
        liveEvents = b.liveEvents;
        nativeReconciliation = b.nativeReconciliation;
        if (discoveryInterval.toMillis() < 1
                || releaseDelay.isNegative()
                || observationInterval.toMillis() < 1
                || observationRetryInterval.toMillis() < 1
                || leaseDuration.toMillis() < 100
                || parallelism < 0
                || b.observerParallelism < 1)
            throw new IllegalArgumentException(
                    "Positive poll interval, lease >= 100ms and valid parallelism required");
        var boundExecutors = registry.executors;
        var managedExecutors = new ArrayList<ManagedExecutor>();
        try {
            for (var entry : boundExecutors.entrySet())
                if (entry.getValue() instanceof ManagedExecutor managed) {
                    if (backend == null)
                        throw new IllegalArgumentException(
                                "Managed executors require a local SessionBackend");
                    managedExecutors.add(managed);
                    managed.bind(entry.getKey(), backend);
                }
        } catch (RuntimeException failure) {
            for (var managed : managedExecutors)
                try {
                    managed.close();
                } catch (RuntimeException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            throw failure;
        }
        executors = Map.copyOf(boundExecutors);
        workers = ExecutionThreads.create(parallelism, "durable-worker", this::trackThread);
        // Discovery may block in storage. Its delay must not consume the lease renewal budget.
        heartbeats =
                new ScheduledThreadPoolExecutor(
                        parallelism == 0 ? 4 : Math.min(parallelism, 4),
                        r -> daemon(r, "durable-heartbeat"));
        heartbeats.setRemoveOnCancelPolicy(true);
        observers =
                new ScheduledThreadPoolExecutor(
                        b.observerParallelism, r -> daemon(r, "durable-observer"));
        observers.setRemoveOnCancelPolicy(true);
        observers.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        awaitDeadlines =
                new ScheduledThreadPoolExecutor(1, r -> daemon(r, "durable-await-deadline"));
        awaitDeadlines.setRemoveOnCancelPolicy(true);
        awaitCompletions =
                ExecutionThreads.create(0, "durable-await-completion", this::trackThread);
    }

    public static Builder builder() {
        return new Builder();
    }

    public SessionBackend backend() {
        ensureOpen();
        if (backend == null)
            throw new IllegalStateException("Runtime uses public transport, not a local Backend");
        return backend;
    }

    public record Capabilities(
            String protocolVersion,
            SessionBackend.Capabilities backend,
            Map<String, HarnessAdapter.Capabilities> harnesses,
            List<String> resolvedHarnesses,
            Map<String, Executor.Capabilities> executors) {}

    /** Capabilities of one pinned definition, including a dynamically resolved Harness. */
    public record DefinitionCapabilities(
            String protocolVersion,
            ThreadSpec definition,
            SessionBackend.Capabilities backend,
            HarnessAdapter.Capabilities harness,
            Map<String, Executor.Capabilities> executors) {}

    public Capabilities executionCapabilities() {
        backend();
        var result = new LinkedHashMap<String, HarnessAdapter.Capabilities>();
        harnesses.forEach((key, value) -> result.put(key, value.adapter().capabilities()));
        return new Capabilities(
                DurableProtocol.VERSION,
                backend.capabilities(),
                Map.copyOf(result),
                resolvers.keySet().stream().sorted().toList(),
                executorCapabilities());
    }

    /** Does not claim a Turn or invoke inference. Resolver I/O may block; call off event loops. */
    public DefinitionCapabilities capabilities(ThreadSpec definition) {
        backend();
        return new DefinitionCapabilities(
                DurableProtocol.VERSION,
                definition,
                backend.capabilities(),
                adapter(definition).capabilities(),
                executorCapabilities());
    }

    private Map<String, Executor.Capabilities> executorCapabilities() {
        var result = new LinkedHashMap<String, Executor.Capabilities>();
        executors.forEach((key, value) -> result.put(key, value.capabilities()));
        return Map.copyOf(result);
    }

    private HarnessAdapter adapter(ThreadSpec definition) {
        Objects.requireNonNull(definition);
        var resolver = resolvers.get(definition.harness());
        var registration =
                versions.get(
                        DurableJson.hash(
                                List.of(definition.harness(), definition.definitionVersion())));
        HarnessAdapter adapter =
                resolver != null
                        ? resolver.apply(definition)
                        : registration == null ? null : registration.adapter();
        if (adapter == null
                || !adapter.capabilities().stateVersion().equals(definition.stateVersion()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Pinned Harness definition/state version is unavailable");
        return adapter;
    }

    JsonNode call(String operation, Object... fields) {
        var payload = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) payload.put((String) fields[i], fields[i + 1]);
        return invoke(
                new DurableProtocol.Request(
                        DurableProtocol.VERSION, operation, DurableJson.value(payload)));
    }

    /** Public capabilities available through this local or remote Runtime. */
    public JsonNode capabilities() {
        return call("capabilities");
    }

    public DurableSession createSession(SessionKey key, String definition) {
        return createSession(key, definition, DurableJson.value(null));
    }

    public DurableSession createSession(SessionKey key, String definition, JsonNode metadata) {
        var created =
                DurableJson.convert(
                        call(
                                "createSession",
                                "session",
                                key,
                                "definition",
                                definition,
                                "metadata",
                                metadata),
                        SessionView.class);
        return new DurableSession(this, created.key());
    }

    public DurableSession getSession(SessionKey key) {
        call("getSession", "session", key);
        return new DurableSession(this, key);
    }

    public SessionPage listSessions(String namespace, String cursor, int limit) {
        return DurableJson.convert(
                call("listSessions", "namespace", namespace, "cursor", cursor, "limit", limit),
                SessionPage.class);
    }

    /** Restricted, schema-validated public operation binding for transport adapters. */
    public JsonNode invoke(DurableProtocol.Request request) {
        ensureOpen();
        DurableProtocol.validateRequest(DurableProtocol.Endpoint.USER, DurableJson.value(request));
        var result = transport == null ? operations.invoke(request) : transport.apply(request);
        return DurableProtocol.response(
                DurableProtocol.Endpoint.USER,
                request.operation(),
                DurableJson.value(new DurableProtocol.Response(DurableProtocol.VERSION, result)));
    }

    JsonNode localUserCapabilities() {
        return DurableJson.value(
                Map.of(
                        "protocolVersion",
                        DurableProtocol.VERSION,
                        "operations",
                        DurableOperations.OPERATIONS,
                        "definitions",
                        definitions.keySet().stream().sorted().toList(),
                        "checkpointHarnesses",
                        restorers.keySet().stream().sorted().toList()));
    }

    ThreadBinding binding(SessionKey key, String name) {
        var selected =
                definitionResolver == null
                        ? definitions.get(name)
                        : definitionResolver.apply(key, name);
        if (selected == null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Definition is unavailable");
        return selected;
    }

    List<CheckpointCandidate> checkpointHistory(ThreadKey thread, long after, int limit) {
        return backend.checkpointHistory(thread, after, limit).stream()
                .map(
                        item ->
                                item.eligibility() == CheckpointEligibility.CANDIDATE
                                                && !restorers.containsKey(item.metadata().harness())
                                        ? new CheckpointCandidate(
                                                item.metadata(),
                                                item.settled(),
                                                CheckpointEligibility.RESTORER_UNAVAILABLE)
                                        : item)
                .toList();
    }

    CommitReceipt restore(CheckpointRestore request) {
        var restorer = restorers.get(request.target().harness());
        if (restorer == null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Checkpoint restore is unsupported by this host");
        return restorer.apply(backend, request);
    }

    Wakeups wakeups() {
        return backend == null ? Wakeups.none() : backend.wakeups();
    }

    SessionEventPush sessionEventPush(SessionKey session) {
        return backend == null ? null : backend.sessionEventPush(session);
    }

    LiveEvents liveEvents() {
        return liveEvents;
    }

    CompletionStage<TurnView> await(DurableThread session, String turnId, Duration timeout) {
        ensureOpen();
        if (timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("Positive timeout required");
        long deadline = System.nanoTime() + timeout.toNanos();
        var result = new CompletableFuture<TurnView>();
        waits.add(result);
        var enqueued = new AtomicBoolean();
        Runnable expire =
                () ->
                        result.completeExceptionally(
                                new TimeoutException(
                                        "Timed out observing Turn "
                                                + session.key()
                                                + "/"
                                                + turnId));
        Runnable check =
                () -> {
                    if (result.isDone()) return;
                    try {
                        ensureOpen();
                        var view =
                                DurableJson.convert(
                                        session.call("getTurn", "turnId", turnId), TurnView.class);
                        if (view.status().terminal()) {
                            result.complete(view);
                            return;
                        }
                    } catch (RuntimeException error) {
                        if (!transientFailure(error)) {
                            result.completeExceptionally(error);
                            return;
                        }
                    }
                };
        AutoCloseable notification = observeWait(session.key().session(), result, enqueued, check);
        result.whenComplete(
                (view, error) -> {
                    waits.remove(result);
                    try {
                        notification.close();
                    } catch (Exception failure) {
                        reportError(session.key().session(), failure);
                    }
                });
        try {
            var scheduled =
                    observers.scheduleWithFixedDelay(
                            check, 0, observationInterval.toMillis(), TimeUnit.MILLISECONDS);
            result.whenComplete((view, error) -> scheduled.cancel(false));
            // Status reads and inline future callbacks can both block.
            var expiration =
                    awaitDeadlines.schedule(
                            () -> awaitCompletions.execute(expire),
                            Math.max(0, deadline - System.nanoTime()),
                            TimeUnit.NANOSECONDS);
            result.whenComplete((view, error) -> expiration.cancel(false));
        } catch (RejectedExecutionException error) {
            result.completeExceptionally(error);
        }
        return result;
    }

    private AutoCloseable observeWait(
            SessionKey session,
            CompletableFuture<TurnView> result,
            AtomicBoolean enqueued,
            Runnable check) {
        try {
            return wakeups()
                    .subscribe(
                            key -> {
                                if (!session.equals(key)
                                        || result.isDone()
                                        || !enqueued.compareAndSet(false, true)) return;
                                try {
                                    observers.execute(
                                            () -> {
                                                enqueued.set(false);
                                                check.run();
                                            });
                                } catch (RejectedExecutionException stopped) {
                                    enqueued.set(false);
                                }
                            });
        } catch (RuntimeException error) {
            reportError(session, error);
            return () -> {};
        }
    }

    SessionEventSubscription subscribeEvents(
            DurableSession session,
            EventFilter filter,
            EventStreamOptions options,
            Consumer<SessionStreamEvent> events) {
        synchronized (subscriptions) {
            ensureOpen();
            var subscription =
                    new SessionEventSubscription(
                            session,
                            filter,
                            options,
                            events,
                            error -> reportError(session.key(), error),
                            observers,
                            observationInterval,
                            observationRetryInterval,
                            subscriptions::remove);
            subscriptions.add(subscription);
            try {
                subscription.start();
                return subscription;
            } catch (RuntimeException error) {
                subscription.close();
                throw error;
            }
        }
    }

    public Throwable lastFailure(ThreadKey key) {
        return failures.get(key);
    }

    /** Cumulative metrics for this Runtime instance. */
    public TurnSchedulingStatistics schedulingStatistics() {
        return scheduling.snapshot();
    }

    /**
     * Starts this Brain host and any managed executor transports.
     *
     * <p>Applications call this once for the top-level Brain component. It is safe to call again.
     * API-only runtimes are intentionally not started.
     */
    public void start() {
        ensureOpen();
        ensureExecution();
        if (started.compareAndSet(false, true)) {
            try {
                executors.values().stream()
                        .filter(ManagedExecutor.class::isInstance)
                        .map(ManagedExecutor.class::cast)
                        .forEach(ManagedExecutor::open);
            } catch (RuntimeException error) {
                close();
                throw error;
            }
            Wakeups wakeups = backend.wakeups();
            if (wakeups instanceof TurnScheduler scheduler) {
                try {
                    wakeupSubscription =
                            scheduler.start(backend, owner, this::advance, this::refreshOwner);
                } catch (RuntimeException error) {
                    close();
                    throw error;
                }
            } else {
                try {
                    wakeupSubscription = wakeups.subscribe(this::wake);
                } catch (RuntimeException error) {
                    reportError(null, error);
                }
            }
            if (!(wakeups instanceof TurnScheduler)) {
                timer.scheduleWithFixedDelay(
                        this::scanSafely, 0, discoveryInterval.toMillis(), TimeUnit.MILLISECONDS);
            }
        }
    }

    /** A non-blocking optional wakeup. Durable discovery repairs dropped or duplicate hints. */
    public void wake(SessionKey key) {
        Objects.requireNonNull(key);
        if (!started.get() || closed.get() || !pendingWakeups.add(key)) return;
        try {
            timer.execute(
                    () -> {
                        pendingWakeups.remove(key);
                        if (closed.get() || !accepting.get()) return;
                        try {
                            for (var definition : discover(key, Source.SESSION_HINT)) {
                                if (!offer(
                                        definition.key(),
                                        new Active(null, definition),
                                        Source.SESSION_HINT)) return;
                            }
                        } catch (RuntimeException error) {
                            reportError(key, error);
                        }
                    });
        } catch (RejectedExecutionException stopped) {
            pendingWakeups.remove(key);
        }
    }

    /** Callback admission is bounded; true means admitted or already active, never completed. */
    public boolean offer(ThreadKey key) {
        return offer(key, null, Source.MANUAL);
    }

    private CompletionStage<Boolean> advance(TurnDispatch dispatch) {
        var definition = dispatch.binding();
        if (!resolvers.containsKey(definition.harness())) {
            var registration =
                    versions.get(
                            DurableJson.hash(
                                    List.of(definition.harness(), definition.definitionVersion())));
            if (registration == null
                    || !registration
                            .adapter()
                            .capabilities()
                            .stateVersion()
                            .equals(definition.stateVersion()))
                return CompletableFuture.completedFuture(false);
        }
        var invocation = new Active(dispatch, new ThreadSpec(dispatch.thread(), definition));
        // Keep the broker delivery pending until the Thread is durably claimed.
        synchronized (active) {
            while (accepting.get()
                    && !closed.get()
                    && !active.containsKey(dispatch.thread())
                    && capacity.availablePermits() == 0) {
                var queued = waitingDispatches.get(dispatch);
                if (queued != null) {
                    scheduling.duplicate();
                    return queued.completion;
                }
                if (waitingDispatches.size() < MAX_WAITING_DISPATCHES) {
                    waitingDispatches.put(dispatch, invocation);
                    return invocation.completion;
                }
                try {
                    active.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return CompletableFuture.completedFuture(false);
                }
            }
            if (!offer(dispatch.thread(), invocation, Source.MQ))
                invocation.completion.complete(false);
        }
        return invocation.completion;
    }

    private void refreshOwner(TurnSignal signal) {
        var invocation = active.get(signal.thread());
        if (closed.get() || invocation == null || !signal.matches(invocation.lease)) return;
        var known = invocation.controls.get();
        if (known != null && signal.sequence() <= known.state().sequence()) return;
        var previous =
                invocation.controlNotice.getAndAccumulate(
                        signal,
                        (old, fresh) ->
                                old == null || old.sequence() < fresh.sequence() ? fresh : old);
        if (previous != null && signal.sequence() <= previous.sequence()) return;
        if (signal.cancellationRequested()) interruptActive(signal.thread(), invocation, true);
    }

    private void interruptActive(ThreadKey key, Active invocation, boolean onlyWhileInvoking) {
        synchronized (active) {
            if (active.get(key) != invocation || onlyWhileInvoking && !invocation.invoking) return;
        }
        // Run the adapter's local stop hook before fencing: once stopped/interrupt is set, every
        // journal write is rejected, so partial output must be committed first.
        runLocalAbort(invocation);
        synchronized (active) {
            if (active.get(key) != invocation) return;
            if (invocation.stopped.compareAndSet(false, true)) invocation.thread.interrupt();
        }
    }

    private static void runLocalAbort(Active invocation) {
        Runnable abort = invocation.localAbort;
        if (abort == null) return;
        try {
            abort.run();
        } catch (RuntimeException ignored) {
            // Best effort: a broken stop hook must not prevent fencing the invocation.
        }
    }

    /** Cancel the local attempt in the same process; a remote deployment has no Active. */
    public void cancelLocal(ThreadKey key, String turnId) {
        Active invocation = active.get(key);
        if (invocation == null && turnId != null) {
            for (Active candidate : active.values()) {
                if (candidate.lease != null && turnId.equals(candidate.lease.turnId())) {
                    invocation = candidate;
                    break;
                }
            }
        }
        if (invocation == null) return;
        runLocalAbort(invocation);
        invocation.stopped.set(true);
        Thread thread = invocation.thread;
        if (thread != null) thread.interrupt();
    }

    private boolean offer(ThreadKey key, Active invocation, Source source) {
        ensureExecution();
        Objects.requireNonNull(key);
        TurnDispatch dispatch = invocation == null ? null : invocation.dispatch;
        Active admitted = invocation == null ? new Active(null, null) : invocation;
        synchronized (active) {
            if (closed.get() || !accepting.get()) return false;
            var running = active.get(key);
            if (running != null) {
                running.wakeAgain |= source == Source.SESSION_HINT;
                if (dispatch == null) return true;
                if (dispatch.equals(running.dispatch)) {
                    scheduling.duplicate();
                    running.completion.thenAccept(admitted.completion::complete);
                } else if (running.next != null && dispatch.equals(running.next.dispatch)) {
                    scheduling.duplicate();
                    running.next.completion.thenAccept(admitted.completion::complete);
                } else if (running.next == null
                        || dispatch.generation() > running.next.dispatch.generation()) {
                    if (running.next != null) running.next.completion.complete(false);
                    running.next = admitted;
                } else {
                    return false;
                }
                return true;
            }
            if (!capacity.tryAcquire()) return false;
            active.put(key, admitted);
        }
        try {
            workers.execute(
                    () -> {
                        try {
                            process(key, admitted, dispatch, source);
                        } catch (RuntimeException error) {
                            failures.put(key, error);
                            reportError(key.session(), error);
                        } finally {
                            finished(key, admitted);
                        }
                    });
            return true;
        } catch (RejectedExecutionException stopped) {
            finished(key, admitted);
            return false;
        }
    }

    private void finished(ThreadKey key, Active invocation) {
        Active next;
        boolean wakeAgain;
        synchronized (active) {
            if (!active.remove(key, invocation)) return;
            capacity.release();
            next = invocation.next;
            wakeAgain = invocation.wakeAgain;
            if (next != null && !offer(key, next, Source.MQ)) next.completion.complete(false);
            var pending = waitingDispatches.values().iterator();
            while (capacity.availablePermits() > 0 && pending.hasNext()) {
                var waiting = pending.next();
                pending.remove();
                if (!offer(waiting.dispatch.thread(), waiting, Source.MQ))
                    waiting.completion.complete(false);
            }
            active.notifyAll();
        }
        invocation.completion.complete(false);
        if (next == null && wakeAgain)
            offer(key, new Active(null, invocation.definition), Source.SESSION_HINT);
    }

    private void stopWaitingDispatches() {
        synchronized (active) {
            for (var waiting : waitingDispatches.values()) waiting.completion.complete(false);
            waitingDispatches.clear();
            active.notifyAll();
        }
    }

    /** Stops new admission and lets current invocations reach their next durable boundary. */
    public boolean drain(Duration timeout) throws InterruptedException {
        if (timeout.isNegative()) throw new IllegalArgumentException("Negative drain timeout");
        boolean wasAccepting = accepting.getAndSet(false);
        stopWaitingDispatches();
        if (wasAccepting
                && wakeupSubscription != null
                && backend.wakeups() instanceof TurnScheduler scheduler) scheduler.quiesce();
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (active) {
            while (!active.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(active, remaining);
            }
        }
        return true;
    }

    private void scanSafely() {
        try {
            if (closed.get() || !accepting.get()) return;
            deliverPendingThreadResults();
            if (capacity.availablePermits() == 0) return;
            for (var definition : discover(null, Source.DATABASE)) {
                if (!offer(definition.key(), new Active(null, definition), Source.DATABASE)) return;
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) throw fatal;
            reportError(null, e);
        }
    }

    private void deliverPendingThreadResults() {
        for (var delivery : backend.pendingThreadResults(100)) {
            try {
                backend.deliverThreadResult(delivery);
            } catch (RuntimeException error) {
                reportError(delivery.target().session(), error);
            }
        }
    }

    private List<ThreadSpec> discover(SessionKey key, Source source) {
        int limit = parallelism == 0 ? 1000 : Math.min(1000, parallelism);
        try {
            var types = selectors();
            var ready =
                    key == null ? backend.ready(types, limit) : backend.ready(key, types, limit);
            scheduling.scan(source, ready.isEmpty(), false);
            return ready;
        } catch (RuntimeException error) {
            scheduling.scan(source, false, true);
            throw error;
        }
    }

    private List<HarnessSelector> selectors() {
        var types = new HashSet<HarnessSelector>();
        resolvers.keySet().forEach(name -> types.add(HarnessSelector.all(name)));
        versions.values().stream()
                .filter(value -> !resolvers.containsKey(value.harness()))
                .forEach(
                        value ->
                                types.add(
                                        new HarnessSelector(
                                                value.harness(),
                                                value.definitionVersion(),
                                                value.adapter().capabilities().stateVersion())));
        return List.copyOf(types);
    }

    /** Deterministic host/test entry point; does not start a background scheduler. */
    public void tick(ThreadKey key) {
        ensureOpen();
        ensureExecution();
        deliverPendingThreadResults();
        Active invocation = new Active(null, null);
        synchronized (active) {
            if (closed.get() || !accepting.get() || active.putIfAbsent(key, invocation) != null)
                return;
        }
        try {
            process(key, invocation, null, Source.MANUAL);
            deliverPendingThreadResults();
        } finally {
            synchronized (active) {
                active.remove(key, invocation);
                if (invocation.next != null) invocation.next.completion.complete(false);
                active.notifyAll();
            }
        }
    }

    private ClaimOutcome claim(
            ThreadKey key,
            TurnDispatch dispatch,
            String claimId,
            RecoveryPolicy recoveryPolicy,
            HarnessAdapter.Features features) {
        return backend.claimForExecution(
                key, dispatch, claimId, leaseDuration, recoveryPolicy, features);
    }

    private void process(ThreadKey key, Active activeCall, TurnDispatch dispatch, Source source) {
        activeCall.thread = Thread.currentThread();
        String claimId = owner + ":" + UUID.randomUUID();
        var policy = Objects.requireNonNull(settings.apply(key), "Missing Durable settings");
        var recoveryPolicy = policy.recoveryPolicy();
        // Discovery and broker deliveries already carry the pinned definition.
        var definition =
                activeCall.definition != null
                        ? activeCall.definition
                        : backend.thread(key).definition();
        HarnessAdapter harness;
        try {
            harness = adapter(definition);
        } catch (DurableException error) {
            if (error.code() != DurableException.Code.INCOMPATIBLE) throw error;
            // A stale notification must not activate a Turn without its adapter guarantees.
            failures.put(key, error);
            reportError(key.session(), error);
            activeCall.completion.complete(false);
            return;
        }
        var features = harness.capabilities().features();
        ClaimOutcome claimed;
        var claimEvent = TurnClaimEvent.start(dispatch, source);
        try {
            try {
                claimed = claim(key, dispatch, claimId, recoveryPolicy, features);
            } catch (DurableException error) {
                if (dispatch != null && error.code() == DurableException.Code.NOT_FOUND) {
                    if (claimEvent != null)
                        claimEvent.finish(ClaimOutcome.unavailable(ClaimStatus.NO_WORK));
                    activeCall.completion.complete(true);
                    return;
                }
                if (error.code() != DurableException.Code.UNAVAILABLE) throw error;
                claimed = claim(key, dispatch, claimId, recoveryPolicy, features);
            }
        } catch (RuntimeException error) {
            if (claimEvent != null) claimEvent.commit();
            scheduling.claimError(source);
            throw error;
        }
        if (claimEvent != null) claimEvent.finish(claimed);
        scheduling.claim(source, claimed);
        Lease lease = claimed.lease();
        if (lease == null) {
            activeCall.completion.complete(
                    switch (claimed.status()) {
                        case NO_WORK, STALE_DISPATCH, WAITING -> true;
                        default -> false;
                    });
            return;
        }
        activeCall.lease = lease;
        // The claim has committed and made its lease deadline discoverable. Broker delivery
        // only hands off ownership; recovery of an interrupted invocation belongs to the store.
        activeCall.completion.complete(true);
        HarnessContext context = null;
        ScheduledFuture<?> heartbeat = null;
        try {
            if (closed.get()) return;
            heartbeat =
                    heartbeats.scheduleWithFixedDelay(
                            () -> {
                                try {
                                    if (activeCall.stopped.get()) return;
                                    long startedAt = System.nanoTime();
                                    var control = backend.renewControl(lease, leaseDuration);
                                    updateControl(activeCall, control, startedAt);
                                    if (activeCall.invoking && control.cancellationRequested())
                                        interruptActive(key, activeCall, true);
                                } catch (RuntimeException e) {
                                    interruptActive(key, activeCall, false);
                                }
                            },
                            Math.max(25, leaseDuration.toMillis() / 3),
                            Math.max(25, leaseDuration.toMillis() / 3),
                            TimeUnit.MILLISECONDS);
            long frameStartedAt = System.nanoTime();
            Frame frame = recoverFrame(claimed);
            if (activeCall.stopped.get()) {
                // The attempt was fenced (stop). A cancelled Turn still needs its terminal
                // settlement, which must run on a context that is not gated by the stop flag:
                // the lease is still ours, so the closing commit is a normal write.
                if (frame.turn().status() == TurnStatus.CANCELLING)
                    settleCancelled(activeCall, lease);
                return;
            }
            if (frame.turn().status() == TurnStatus.PAUSING) return;
            if (frame.delegationPolicy() != null && !harness.supportsDelegationPolicy())
                throw new DurableException(
                        DurableException.Code.INVALID,
                        "Harness cannot enforce the delegated tool restrictions");
            if (!resolveTools(lease, frame, activeCall)) return;
            var pending =
                    frame.tools().stream()
                            .filter(tool -> !tool.result().state().terminal())
                            .toList();
            if (!pending.isEmpty()
                    && !frame.turn().cancellationRequested()
                    && !recoveryStopped(frame.turn())
                    && pending.stream()
                            .allMatch(
                                    tool ->
                                            executors.get(tool.request().call().executor())
                                                    instanceof BatchDispatchExecutor))
                return; // The outbox owns retries and the result transaction makes the Thread
            // ready.
            if (!pending.isEmpty()) {
                frameStartedAt = System.nanoTime();
                frame = backend.frame(lease);
            }
            updateControl(
                    activeCall,
                    new LeaseControl(
                            frame.turn().status(),
                            frame.turn().cancellationRequested(),
                            frame.turn().revision(),
                            lease.expiresAt(),
                            frame.now(),
                            frame.controlSequence()),
                    frameStartedAt);
            var startupControl = activeCall.controls.get().current(activeCall.controlNotice.get());
            if (frame.turn().status() == TurnStatus.PAUSING
                    || startupControl.status() == TurnStatus.PAUSING
                    || !accepting.get()) return;
            context = context(activeCall, lease, frame, policy);
            if (frame.turn().cancellationRequested() || startupControl.cancellationRequested()) {
                // An UNKNOWN tool outcome is not ExecutionState.terminal(), but it must not block
                // cancellation: settle() synthesizes an INTERRUPTED result for such calls. Waiting
                // for all tools to be terminal would park CANCELLING forever and starve the queue.
                harness.settle(context, TurnStatus.CANCELLED, null);
                return;
            }
            if (recoveryStopped(frame.turn())) {
                settleFailure(frame, context);
                return;
            }
            if (frame.tools().stream()
                    .anyMatch(t -> !t.applied() && !t.result().state().terminal())) return;
            WaitCondition wait = frame.turn().waiting();
            if (wait != null
                    && (wait.deadline() == 0 || wait.deadline() > frame.now())
                    && frame.signals().stream().noneMatch(signal -> wait.matches(signal.key())))
                return;
            if (policy.hasModelLimits() && !features.modelAccounting())
                throw new DurableException(
                        DurableException.Code.INVALID,
                        "Turn limits require model accounting by the Harness adapter");
            activeCall.invoking = true;
            harness.execute(context);
            activeCall.invoking = false;
            failures.remove(key);
        } catch (Exception error) {
            if (!closed.get()
                    && !activeCall.stopped.get()
                    && !(error instanceof DurableException d
                            && d.code() == DurableException.Code.FENCED)) {
                try {
                    if (backend.turn(key, lease.turnId()).status() == TurnStatus.PAUSING) return;
                } catch (RuntimeException unavailable) {
                    // Keep the original failure if the pause intent cannot be confirmed.
                }
                failures.put(key, error);
                reportError(key.session(), error);
                // Another host may resolve an unavailable pinned definition. Ownership loss and
                // host shutdown likewise do not consume the invocation retry budget.
                if (!(error instanceof DurableException d
                        && d.code() == DurableException.Code.INCOMPATIBLE)) {
                    try {
                        var failure =
                                new Failure(
                                        retryableFailure.test(error),
                                        error.getMessage() == null
                                                ? error.getClass().getSimpleName()
                                                : error.getMessage(),
                                        recoveryPolicy);
                        try {
                            backend.recordFailure(lease, failure);
                        } catch (DurableException uncertain) {
                            if (uncertain.code() != DurableException.Code.UNAVAILABLE)
                                throw uncertain;
                            // The lease epoch is the report identity, including after response
                            // loss.
                            backend.recordFailure(lease, failure);
                        }
                        var latest = backend.frame(lease);
                        if (recoveryStopped(latest.turn())) {
                            context = context(activeCall, lease, latest, policy);
                            settleFailure(latest, context);
                        }
                    } catch (Exception recordingError) {
                        if (!(recordingError instanceof DurableException d
                                && d.code() == DurableException.Code.FENCED))
                            reportError(key.session(), recordingError);
                    }
                }
            }
        } finally {
            if (heartbeat != null) heartbeat.cancel(false);
            // Shutdown and cancellation can interrupt an invocation before it reaches release.
            Thread.interrupted();
            // An interrupted execution skips the cancel branch in `try`, so the cancelled Turn
            // has to be settled here while the lease is still ours. settleCancelled is idempotent
            // and only acts on a CANCELLING Turn.
            if (activeCall.stopped.get() && lease != null) settleCancelled(activeCall, lease);
            if (context == null || !context.ownershipReleased()) {
                try {
                    backend.release(lease, accepting.get() ? releaseDelay : Duration.ZERO);
                } catch (DurableException e) {
                    if (e.code() != DurableException.Code.FENCED) reportError(key.session(), e);
                }
            }
            // Do not leak a cancellation interrupt into the next session on this pooled worker.
            Thread.interrupted();
        }
    }

    private Frame recoverFrame(ClaimOutcome claimed) {
        if (!FrameLoadEvent.TYPE.isEnabled()) return backend.recover(claimed);
        var event = new FrameLoadEvent();
        event.turnId = claimed.lease().turnId();
        event.begin();
        try {
            var frame = backend.recover(claimed);
            event.recovered = true;
            return frame;
        } finally {
            event.commit();
        }
    }

    private static boolean recoveryStopped(TurnView turn) {
        return turn.recovery() != null && !turn.recovery().retryAllowed();
    }

    private HarnessContext context(
            Active activeCall, Lease lease, Frame frame, DurableSettings policy) {
        return new HarnessContext(
                backend,
                lease,
                activeCall.stopped,
                liveEvents,
                () -> !accepting.get(),
                frame,
                () -> observeControl(activeCall, lease),
                policy,
                abort -> activeCall.localAbort = abort,
                nativeReconciliation);
    }

    /**
     * Settles a cancelled Turn whose attempt was already fenced. The closing commit is a normal
     * write under our still-valid lease; it uses a context whose stop flag is independent so the
     * settlement is not blocked by the fence that stopped execution.
     */
    private void settleCancelled(Active activeCall, Lease lease) {
        try {
            // The worker thread was interrupted to stop execution. Settlement is the closing
            // write of this attempt, so clear the interrupt flag before it performs journal IO.
            Thread.interrupted();
            Frame fresh = backend.frame(lease);
            if (fresh.turn().status() != TurnStatus.CANCELLING) return;
            var settling =
                    new HarnessContext(
                            backend,
                            lease,
                            new AtomicBoolean(false),
                            liveEvents,
                            () -> !accepting.get(),
                            fresh,
                            () -> observeControl(activeCall, lease),
                            Objects.requireNonNull(
                                    settings.apply(lease.thread()), "Missing Durable settings"),
                            abort -> activeCall.localAbort = abort,
                            nativeReconciliation);
            adapter(fresh.definition()).settle(settling, TurnStatus.CANCELLED, null);
        } catch (Exception failure) {
            // A later claim or recovery retries; do not crash the worker.
            reportError(lease.thread().session(), failure);
        }
    }

    private void settleFailure(Frame frame, HarnessContext context) throws Exception {
        if (frame.turn().cancellationRequested()
                || frame.turn().status() == TurnStatus.PAUSING
                || frame.tools().stream().anyMatch(t -> !t.result().state().terminal())) return;
        adapter(frame.definition())
                .settle(context, TurnStatus.FAILED, frame.turn().recovery().message());
    }

    private static boolean transientFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof DurableException failure)
                return failure.code() == DurableException.Code.UNAVAILABLE
                        || failure.code() == DurableException.Code.CONFLICT;
            if (cause instanceof IOException
                    || cause instanceof UncheckedIOException
                    || cause instanceof TimeoutException) return true;
            if (cause == cause.getCause()) break;
        }
        return false;
    }

    private record DispatchGroup(String route, RunStepRef origin, String individualExecution) {
        private static DispatchGroup of(ExecutionRequest request) {
            var origin = request.call().origin();
            return new DispatchGroup(
                    request.call().executor(),
                    origin,
                    origin == null || origin.stepId() == null ? request.executionId() : null);
        }
    }

    private boolean resolveTools(Lease lease, Frame frame, Active activeCall) {
        var tools = frame.tools();
        boolean stopping = frame.turn().cancellationRequested() || recoveryStopped(frame.turn());
        var batches = new LinkedHashMap<DispatchGroup, List<ToolExecution>>();
        var handled = new HashSet<DispatchGroup>();
        for (var tool : tools) {
            var request = tool.request();
            if (!tool.result().state().terminal()
                    && executors.get(request.call().executor()) instanceof BatchDispatchExecutor)
                batches.computeIfAbsent(DispatchGroup.of(request), ignored -> new ArrayList<>())
                        .add(tool);
        }
        for (var tool : tools) {
            if (tool.result().state().terminal()) continue;
            if (!accepting.get() || activeCall.stopped.get()) return false;
            var request = tool.request();
            var executor = executors.get(request.call().executor());
            if (executor == null)
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE, "Executor is not registered");
            if (!stopping && executor instanceof BatchDispatchExecutor batchExecutor) {
                var group = DispatchGroup.of(request);
                if (handled.add(group))
                    dispatchBatch(lease, batches.get(group), batchExecutor, activeCall);
                continue;
            }
            if (stopping
                    && tool.dispatchAttempted()
                    && executor instanceof BatchDispatchExecutor batchExecutor
                    && batchExecutor.dispatchCancellation(lease, request)) continue;
            var current = backend.turn(lease.thread(), lease.turnId());
            if (current.status() == TurnStatus.PAUSING) return false;
            boolean cancel = current.cancellationRequested() || recoveryStopped(current);
            resolve(lease, tool, executor, cancel, activeCall);
        }
        return !activeCall.stopped.get();
    }

    private void dispatchBatch(
            Lease lease,
            List<ToolExecution> tools,
            BatchDispatchExecutor executor,
            Active activeCall) {
        if (!accepting.get() || activeCall.stopped.get()) return;
        var requests = new ArrayList<ExecutionRequest>();
        for (var tool : tools) {
            if (!tool.dispatchAttempted()) executor.prepareStart(tool.request());
            requests.add(tool.request());
        }
        try {
            executor.dispatchBatch(lease, List.copyOf(requests));
        } catch (DurableException error) {
            if (error.code() != DurableException.Code.CONFLICT) throw error;
            var current = backend.turn(lease.thread(), lease.turnId());
            if (!current.cancellationRequested()
                    && current.status() != TurnStatus.PAUSING
                    && !recoveryStopped(current)) throw error;
        }
    }

    private ToolExecution prepareDispatch(Lease lease, ToolExecution tool, Executor executor) {
        if (!tool.dispatchAttempted()) executor.prepareStart(tool.request());
        try {
            return backend.beginDispatch(
                    lease,
                    tool.request().executionId(),
                    tool.dispatchAttempted() ? null : executor.capabilities());
        } catch (DurableException conflict) {
            if (conflict.code() == DurableException.Code.CONFLICT) {
                var current = backend.turn(lease.thread(), lease.turnId());
                if (current.cancellationRequested()
                        || current.status() == TurnStatus.PAUSING
                        || recoveryStopped(current)) return null;
            }
            throw conflict;
        }
    }

    private void resolve(
            Lease lease, ToolExecution tool, Executor executor, boolean cancel, Active activeCall) {
        var before = cancel ? tool : prepareDispatch(lease, tool, executor);
        if (before == null || before.result().state().terminal()) return;
        ExecutionResult result;
        activeCall.invoking = !cancel;
        try {
            // Cancellation racing the dispatch marker is visible before calling the provider.
            if (!cancel && backend.turn(lease.thread(), lease.turnId()).cancellationRequested()) {
                cancel = true;
                activeCall.invoking = false;
            }
            if (activeCall.stopped.get() && (!cancel || before.dispatchAttempted())) return;
            result =
                    ExecutionRecovery.resolve(
                            executor,
                            before.request(),
                            before.result(),
                            before.dispatchAttempted(),
                            cancel);
        } finally {
            endProviderCall(activeCall);
        }
        if (result.state().terminal()) {
            backend.acceptResult(lease.thread(), tool.request().executionId(), result);
        } else {
            backend.acceptResult(lease, tool.request().executionId(), result);
        }
    }

    private void endProviderCall(Active activeCall) {
        synchronized (active) {
            activeCall.invoking = false;
            // A provider can return an observation along with its interrupt flag.
            Thread.interrupted();
        }
    }

    private void ensureExecution() {
        if (backend == null || (harnesses.isEmpty() && resolvers.isEmpty()))
            throw new IllegalStateException("Runtime has no Brain execution configuration");
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Runtime closed");
    }

    private void reportError(SessionKey session, Throwable error) {
        try {
            errors.accept(session, error);
        } catch (RuntimeException reportingError) {
            System.getLogger(DurableRuntime.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Durable error callback failed",
                            reportingError);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        accepting.set(false);
        stopWaitingDispatches();
        synchronized (subscriptions) {
            subscriptions.forEach(SessionEventSubscription::close);
        }
        waits.forEach(
                wait -> wait.completeExceptionally(new IllegalStateException("Runtime closed")));
        observers.shutdownNow();
        active.values()
                .forEach(
                        a -> {
                            a.stopped.set(true);
                            if (a.thread != null) a.thread.interrupt();
                        });
        timer.shutdownNow();
        heartbeats.shutdownNow();
        pendingWakeups.clear();
        awaitDeadlines.shutdownNow();
        awaitCompletions.shutdownNow();
        workers.shutdownNow();
        if (wakeupSubscription != null)
            try {
                wakeupSubscription.close();
            } catch (Exception error) {
                reportError(null, error);
            }
        // The host may now close its backend. Allow interrupted readers/writers to return their
        // borrowed connections first. A callback closing its own runtime must never join itself.
        if (!ownedThreads.contains(Thread.currentThread())) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            try {
                for (var executor : List.of(observers, timer, heartbeats, workers))
                    executor.awaitTermination(
                            Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        executors.values().stream()
                .filter(ManagedExecutor.class::isInstance)
                .map(ManagedExecutor.class::cast)
                .forEach(
                        executor -> {
                            try {
                                executor.close();
                            } catch (RuntimeException error) {
                                reportError(null, error);
                            }
                        });
        // Backends and directly registered Executors are caller-owned and may be shared.
    }

    private Thread daemon(Runnable r, String name) {
        Thread t = new Thread(trackThread(r), name);
        t.setDaemon(true);
        return t;
    }

    private Runnable trackThread(Runnable task) {
        return () -> {
            var thread = Thread.currentThread();
            ownedThreads.add(thread);
            try {
                task.run();
            } finally {
                ownedThreads.remove(thread);
            }
        };
    }

    public static final class Builder {
        private SessionBackend backend;
        private Function<DurableProtocol.Request, JsonNode> transport;
        private final List<Consumer<Registry>> registrations = new ArrayList<>();
        private boolean allowCompletionWakeups = true;
        private BiFunction<SessionKey, String, ThreadBinding> definitionResolver;
        private final Map<String, BiFunction<SessionBackend, CheckpointRestore, CommitReceipt>>
                restorers = new LinkedHashMap<>();

        /** Access a remote public operation service without an internal Backend or Brain. */
        public Builder transport(Function<DurableProtocol.Request, JsonNode> value) {
            transport = Objects.requireNonNull(value);
            return this;
        }

        /** Register frozen definition metadata without loading a local Agent or model. */
        public Builder definition(String name, String version, String stateVersion) {
            var binding = new ThreadBinding(name, version, stateVersion);
            registrations.add(registry -> registry.definitions.put(name, binding));
            return this;
        }

        public Builder definitionResolver(BiFunction<SessionKey, String, ThreadBinding> value) {
            definitionResolver = Objects.requireNonNull(value);
            return this;
        }

        public Builder checkpoints(
                String harness,
                BiFunction<SessionBackend, CheckpointRestore, CommitReceipt> value) {
            restorers.put(DurableJson.text(harness, "harness"), Objects.requireNonNull(value));
            return this;
        }

        private final Map<String, Function<ThreadSpec, HarnessAdapter>> resolvers =
                new LinkedHashMap<>();
        private Duration pollInterval;
        private Duration releaseDelay;
        private Duration observationInterval;
        private Duration observationRetryInterval;
        private Duration leaseDuration = Duration.ofSeconds(30);
        private Function<ThreadKey, DurableSettings> settings =
                key -> DurableSettings.builder().build();
        private Predicate<Throwable> retryableFailure = DurableRuntime::transientFailure;
        private LiveEvents liveEvents = LiveEvents.local();
        private boolean nativeReconciliation = false;
        private int parallelism = 4;
        private int observerParallelism = 2;
        private BiConsumer<SessionKey, Throwable> errors =
                (key, e) ->
                        System.getLogger(DurableRuntime.class.getName())
                                .log(System.Logger.Level.WARNING, "Durable invocation failed", e);

        public Builder backend(SessionBackend value) {
            backend = value;
            return this;
        }

        /** Install a complete definition. No Agent instance is created at registration time. */
        public Builder harness(HarnessModule module) {
            Objects.requireNonNull(module);
            registrations.add(
                    registry -> registry.install(module.bind(backend, allowCompletionWakeups)));
            return this;
        }

        /** Upper bound on automatic parent Turns for declarative async subagents on this host. */
        public Builder allowCompletionWakeups(boolean enabled) {
            allowCompletionWakeups = enabled;
            return this;
        }

        public Builder harness(String name, String version, HarnessAdapter adapter) {
            var registration = new Registration(name, version, adapter);
            var binding = registration.binding();
            registrations.add(
                    registry -> {
                        registry.register(registration, false);
                        registry.definitions.put(name, binding);
                    });
            return this;
        }

        /** Resolve frozen definition references; implementations must reject unavailable definitions. */
        public Builder resolver(String harness, Function<ThreadSpec, HarnessAdapter> resolver) {
            resolvers.put(DurableJson.text(harness, "harness"), Objects.requireNonNull(resolver));
            return this;
        }

        public Builder executor(String name, Executor executor) {
            DurableJson.text(name, "executor");
            Objects.requireNonNull(executor);
            registrations.add(registry -> registry.executor(name, executor, false));
            return this;
        }

        public Builder pollInterval(Duration value) {
            pollInterval = Objects.requireNonNull(value);
            return this;
        }

        /** Periodic recovery scan on hosts configured with a TurnScheduler. */
        /** Minimum delay before retrying work that releases its lease. */
        public Builder releaseDelay(Duration value) {
            releaseDelay = Objects.requireNonNull(value);
            return this;
        }

        /** Fallback discovery interval for Turn observers and committed event subscriptions. */
        public Builder observationInterval(Duration value) {
            observationInterval = Objects.requireNonNull(value);
            return this;
        }

        /** Delay before retrying failed committed event reads or callbacks. */
        public Builder observationRetryInterval(Duration value) {
            observationRetryInterval = Objects.requireNonNull(value);
            return this;
        }

        public Builder leaseDuration(Duration value) {
            leaseDuration = Objects.requireNonNull(value);
            return this;
        }

        /** Set execution policies for all Threads on this host. */
        public Builder settings(DurableSettings value) {
            Objects.requireNonNull(value);
            return settings(key -> value);
        }

        /** Resolve a policy snapshot per claim. The resolver must be safe for concurrent use. */
        public Builder settings(Function<ThreadKey, DurableSettings> resolver) {
            settings = Objects.requireNonNull(resolver);
            return this;
        }

        /** Override the current settings' recovery policy. The first recorded failure pins it. */
        public Builder recoveryPolicy(RecoveryPolicy value) {
            Objects.requireNonNull(value);
            var previous = settings;
            return settings(
                    key -> {
                        var current = previous.apply(key);
                        return new DurableSettings(
                                value,
                                current.modelRetry(),
                                current.maxModelCallsPerTurn(),
                                current.maxTokensPerTurn());
                    });
        }

        /** Pure host classification, for example provider-specific transient model failures. */
        public Builder retryableFailure(Predicate<Throwable> value) {
            retryableFailure = Objects.requireNonNull(value);
            return this;
        }

        /**
         * Configure best-effort live presentation delivery. The process-local default requires no
         * setup; split API/Brain deployments can provide a shared transport implementation.
         */
        public Builder liveEvents(LiveEvents value) {
            liveEvents = Objects.requireNonNull(value);
            return this;
        }

        /** Maximum concurrently admitted Threads. Zero removes the execution slot limit. */
        /**
         * Declares whether this deployment can supply native tool reconciliation evidence through
         * {@code backend.signal}. Off by default: a deployment without a reconciler must not park
         * interrupted native calls waiting for evidence that will never arrive.
         */
        public Builder nativeReconciliation(boolean value) {
            nativeReconciliation = value;
            return this;
        }

        public Builder parallelism(int value) {
            parallelism = value;
            return this;
        }

        /** Separate callback capacity: slow observers never occupy Agent execution workers. */
        public Builder observerParallelism(int value) {
            observerParallelism = value;
            return this;
        }

        public Builder onError(BiConsumer<SessionKey, Throwable> value) {
            errors = Objects.requireNonNull(value);
            return this;
        }

        public DurableRuntime build() {
            return new DurableRuntime(this);
        }
    }
}
