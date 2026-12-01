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
package io.agentscope.harness.agent.gateway;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.coordination.CancelAwareExecutionHost;
import io.agentscope.harness.agent.coordination.CancelIntent;
import io.agentscope.harness.agent.coordination.CancelIntentStore;
import io.agentscope.harness.agent.coordination.CancelOutcome;
import io.agentscope.harness.agent.coordination.InMemoryCancelIntentStore;
import io.agentscope.harness.agent.coordination.StoreBackedCancelIntentStore;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.gateway.channel.ChannelRuntimeContextRequest;
import io.agentscope.harness.agent.gateway.channel.ChannelRuntimeContextResolver;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Default {@link Gateway} implementation. Routes inbound turns by {@link MsgContext#canonicalKey()},
 * serializes concurrent turns per session via {@link SessionTurnGate}, and dispatches to the
 * appropriate registered {@link HarnessAgent}.
 *
 * <p>This implementation provides:
 * <ul>
 *   <li>Multi-agent registry with fallback to a main agent
 *   <li>Stable session mapping: same {@link MsgContext#canonicalKey()} always resolves to the same
 *       session id, giving each logical conversation its own memory
 *   <li>Per-session fair mutual exclusion preventing concurrent turns from racing
 *   <li>Outbound address tracking for proactive delivery (e.g. subagent announces)
 * </ul>
 */
public final class HarnessGateway implements Gateway, WakeupDispatcher.WakeupTarget {

    private static final Logger log = LoggerFactory.getLogger(HarnessGateway.class);

    private static final List<String> SESSION_NAMESPACE = List.of("gateway", "sessions");
    private static final List<String> ROUTE_NAMESPACE = List.of("gateway", "routes");

    /** Sampling interval while waiting for stop evidence. */
    private static final Duration STOP_PROBE_INTERVAL = Duration.ofMillis(200);

    private final ChannelManager channelManager;
    private final MessageBus messageBus;
    private volatile SessionTurnGate sessionTurnGate = new LocalSessionTurnGate();

    /** Warns once when run visibility is local while stops are shared; see {@link #trustRunGone}. */
    private final AtomicBoolean runGoneUnavailableWarned = new AtomicBoolean();

    private final AtomicReference<HarnessAgent> mainAgent = new AtomicReference<>();
    private final ConcurrentHashMap<String, HarnessAgent> agentRegistry = new ConcurrentHashMap<>();
    private volatile String defaultAgentId = null;

    /** Reverse mapping: session id → canonicalKey (for wakeup-driven runs). */
    private final ConcurrentHashMap<String, String> sessionToGateKey = new ConcurrentHashMap<>();

    /** Live-agent cache for the fast same-node path: subagentId → exposed subagent session. */
    private final ConcurrentHashMap<String, ExposedSession> exposedSessions =
            new ConcurrentHashMap<>();

    /**
     * Durable registry of exposure recipes. Defaults to {@link InMemorySubagentRegistry} (legacy
     * single-process behaviour); a {@link StoreBackedSubagentRegistry} is injected when a
     * distributed store is configured, enabling cross-node / cross-restart resolution.
     */
    private volatile SubagentRegistry subagentRegistry = new InMemorySubagentRegistry();

    /**
     * Rebuilds a subagent {@link Agent} from its type id when the live instance is not present on
     * this node (cross-node / post-restart). {@code null} disables recovery — only cached live
     * sessions are addressable.
     */
    private volatile SubagentMaterializer subagentMaterializer;

    /** session id → last outbound address (for proactive push delivery) */
    private final ConcurrentHashMap<String, OutboundAddress> lastRouteBySession =
            new ConcurrentHashMap<>();

    /**
     * Optional durable store for session→gateKey and session→route mappings. When set, local
     * caches are written through on update and consulted on cache miss (cross-node recovery).
     */
    private volatile BaseStore baseStore;

    /**
     * Where cancel requests are recorded. Process-local by default; replace with a {@link
     * StoreBackedCancelIntentStore} so a request handled by an instance that owns no run still
     * reaches the instance that does.
     */
    private volatile CancelIntentStore cancelIntentStore = new InMemoryCancelIntentStore();

    /**
     * Optional resolver that supplies / replaces the caller {@link RuntimeContext} before gateway
     * identity fields are applied.
     */
    private volatile ChannelRuntimeContextResolver runtimeContextResolver;

    private HarnessGateway(ChannelManager channelManager, MessageBus messageBus) {
        this.channelManager = channelManager;
        this.messageBus = messageBus;
    }

    /** Creates a gateway with a channel manager for outbound delivery. */
    public static HarnessGateway create(ChannelManager channelManager) {
        return new HarnessGateway(Objects.requireNonNull(channelManager, "channelManager"), null);
    }

    /** Creates a gateway with a channel manager and message bus. */
    public static HarnessGateway create(ChannelManager channelManager, MessageBus messageBus) {
        return new HarnessGateway(
                Objects.requireNonNull(channelManager, "channelManager"), messageBus);
    }

    /** Creates a gateway without outbound delivery support. */
    public static HarnessGateway create() {
        return new HarnessGateway(null, null);
    }

    /** Returns the message bus, or null if not configured. */
    public MessageBus messageBus() {
        return messageBus;
    }

    /** The channel manager for outbound delivery, or null if not configured. */
    public ChannelManager channelManager() {
        return channelManager;
    }

    /**
     * Sets an optional {@link ChannelRuntimeContextResolver} used when building the per-turn {@link
     * RuntimeContext}. Passing {@code null} clears any previously configured resolver.
     */
    public void setRuntimeContextResolver(ChannelRuntimeContextResolver runtimeContextResolver) {
        this.runtimeContextResolver = runtimeContextResolver;
    }

    /** Returns the configured {@link ChannelRuntimeContextResolver}, or {@code null}. */
    public ChannelRuntimeContextResolver getRuntimeContextResolver() {
        return runtimeContextResolver;
    }

    /**
     * Replaces the cancel-intent store. Pass a {@link
     * io.agentscope.harness.agent.coordination.StoreBackedCancelIntentStore} when more than one
     * instance can receive a cancel request for the same session.
     */
    public void setCancelIntentStore(CancelIntentStore cancelIntentStore) {
        if (cancelIntentStore != null) {
            this.cancelIntentStore = cancelIntentStore;
        }
    }

    /** Returns the cancel-intent store currently in use. */
    public CancelIntentStore getCancelIntentStore() {
        return cancelIntentStore;
    }

    /**
     * Asks the turn of {@code sessionId} to stop, from whichever instance receives the request.
     *
     * <p>The request is recorded as an intent and answered immediately; it does not wait for the
     * turn to end. The instance holding the run discovers the intent at its next model/tool
     * boundary and aborts, which is the only way a request handled by a node that owns nothing can
     * take effect.
     *
     * <p>Because the intent is session-scoped, a turn that starts later must clear it — {@link
     * #withGatedTurn} does that on entry, so a stop cannot leak into the next turn.
     *
     * @param sessionId the session whose turn should stop
     * @param reason diagnostic label recorded with the intent
     * @return always a value; {@link CancelOutcome#accepted()} when the intent was recorded
     */
    public Mono<CancelOutcome> cancel(String sessionId, String reason) {
        return cancel(sessionId, null, reason);
    }

    /**
     * Asks a specific run of {@code sessionId} to stop. A non-blank {@code runId} fences the intent
     * so it can never stop a later turn of the same session.
     */
    public Mono<CancelOutcome> cancel(String sessionId, String runId, String reason) {
        if (sessionId == null || sessionId.isBlank()) {
            return Mono.just(CancelOutcome.rejected(null, "sessionId is required"));
        }
        String label = reason == null || reason.isBlank() ? "gateway" : reason;
        // resolveSessionGateKey may read the durable store, so keep it off the caller's thread.
        return Mono.fromCallable(() -> resolveSessionGateKey(sessionId))
                .subscribeOn(Schedulers.boundedElastic())
                .defaultIfEmpty(sessionId)
                .flatMap(
                        gateKey -> {
                            CancelIntent intent =
                                    runId == null || runId.isBlank()
                                            ? CancelIntent.sessionScoped(
                                                    label, CancelIntent.DEFAULT_TTL)
                                            : CancelIntent.runScoped(
                                                    runId, label, CancelIntent.DEFAULT_TTL);
                            return cancelIntentStore.request(gateKey, intent).thenReturn(gateKey);
                        })
                .map(
                        gateKey -> {
                            log.info(
                                    "Cancel requested for session={} gateKey={} reason={}",
                                    sessionId,
                                    gateKey,
                                    label);
                            return CancelOutcome.accepted(gateKey);
                        });
    }

    /**
     * Waits for evidence that the turn of {@code sessionId} is no longer running.
     *
     * <p>{@link #cancel} only proves the request was filed. This method looks for one of two pieces
     * of evidence, strongest first:
     *
     * <ul>
     *   <li>{@code turn_observed} — a running turn read the intent and aborted at an execution
     *       boundary. Preferred, because it names the turn that stopped;
     *   <li>{@code run_gone} — the session held no run at all, sampled twice to ride out the gap
     *       between one turn releasing its slot and the next acquiring it. Without this, a stop
     *       requested between two turns waits out the whole timeout and reports "not confirmed"
     *       for a session that was already idle.
     * </ul>
     *
     * <p>{@code run_gone} is reported only when the gate can see the whole cluster (see {@link
     * SessionTurnGate#isDistributed()}). With a shared intent store behind a process-local gate a
     * session running elsewhere reads as idle here, and claiming "stopped" would be worse than
     * saying "not confirmed". Neither answer proves remote children stopped — that is a separate
     * fact owned by the subagent side — nor that already-performed work was rolled back.
     *
     * @param sessionId session whose turn was asked to stop
     * @param timeout how long to wait; {@code null} means 5 seconds
     * @return a confirmed outcome, or {@code notConfirmed} on timeout
     */
    public Mono<CancelOutcome> awaitStopped(String sessionId, Duration timeout) {
        if (sessionId == null || sessionId.isBlank()) {
            return Mono.just(CancelOutcome.rejected(null, "sessionId is required"));
        }
        Duration limit =
                timeout == null || timeout.isZero() || timeout.isNegative()
                        ? Duration.ofSeconds(5)
                        : timeout;
        boolean trustRunGone = trustRunGone();
        return Mono.fromCallable(() -> resolveSessionGateKey(sessionId))
                .subscribeOn(Schedulers.boundedElastic())
                .defaultIfEmpty(sessionId)
                .flatMap(
                        gateKey ->
                                Flux.interval(Duration.ZERO, STOP_PROBE_INTERVAL)
                                        .concatMap(tick -> probeStop(gateKey, trustRunGone))
                                        .scan(StopProbe.START, StopProbe::next)
                                        .skip(1)
                                        .filter(StopProbe::isVerdict)
                                        .next()
                                        .map(probe -> probe.verdict(gateKey))
                                        .timeout(limit)
                                        .onErrorResume(
                                                TimeoutException.class,
                                                error ->
                                                        Mono.just(
                                                                CancelOutcome.notConfirmed(
                                                                        gateKey,
                                                                        "no evidence of a stop"
                                                                                + " within "
                                                                                + limit.toMillis()
                                                                                + "ms")))
                                        .onErrorResume(
                                                error ->
                                                        Mono.just(
                                                                CancelOutcome.notConfirmed(
                                                                        gateKey,
                                                                        "status lookup failed: "
                                                                                + error
                                                                                        .getMessage()))));
    }

    /**
     * Takes one sample of both signals. A failing run lookup is treated as "still running" so an
     * infrastructure hiccup can never be reported as a confirmed stop.
     */
    private Mono<StopProbe> probeStop(String gateKey, boolean trustRunGone) {
        Mono<Boolean> observed =
                cancelIntentStore
                        .find(gateKey)
                        .map(found -> found.isPresent() && found.get().isConsumed())
                        .onErrorReturn(false);
        Mono<Boolean> running =
                trustRunGone
                        ? Mono.fromCallable(() -> sessionTurnGate.isRunning(gateKey))
                                .subscribeOn(Schedulers.boundedElastic())
                                .onErrorReturn(true)
                        : Mono.just(true);
        return Mono.zip(observed, running).map(t -> new StopProbe(t.getT1(), t.getT2(), 0));
    }

    /**
     * Whether "not running on this instance" may be reported as "nothing is running".
     *
     * <p>Two local mechanisms agree on a single process, so the answer is trustworthy. A shared
     * intent store behind a process-local gate does not: stops travel between instances while run
     * visibility does not.
     */
    private boolean trustRunGone() {
        if (sessionTurnGate.isDistributed() || !cancelIntentStore.isDistributed()) {
            return true;
        }
        if (runGoneUnavailableWarned.compareAndSet(false, true)) {
            log.warn(
                    "Stops are shared across instances but run visibility is not: {} is"
                            + " process-local while the intent store is shared. Confirmation will"
                            + " report turn_observed only; install a distributed SessionTurnGate to"
                            + " also confirm run_gone.",
                    sessionTurnGate.getClass().getSimpleName());
        }
        return false;
    }

    /** One sample of "was the request observed?" and "is anything running?". */
    private record StopProbe(boolean observed, boolean running, int idleStreak) {

        /** Seed for {@code scan}: nothing observed, assumed running, no idle samples yet. */
        static final StopProbe START = new StopProbe(false, true, 0);

        /** Consecutive idle samples required before the session counts as gone. */
        private static final int IDLE_SAMPLES = 2;

        static StopProbe next(StopProbe previous, StopProbe sample) {
            if (sample.observed()) {
                return new StopProbe(true, sample.running(), 0);
            }
            return new StopProbe(
                    false, sample.running(), sample.running() ? 0 : previous.idleStreak() + 1);
        }

        boolean isVerdict() {
            return observed || idleStreak >= IDLE_SAMPLES;
        }

        CancelOutcome verdict(String gateKey) {
            return observed
                    ? CancelOutcome.confirmed(gateKey, CancelOutcome.CONFIDENCE_TURN_OBSERVED)
                    : CancelOutcome.runGone(gateKey);
        }
    }

    /**
     * Records an interrupt as a cancel intent, so stopping through {@code agent.interrupt(...)}
     * reaches remote children too. A no-op when no store is configured.
     */
    private HarnessAgent.InterruptListener intentRecordingListener() {
        return (userId, sessionId) ->
                cancel(sessionId, null, "agent-interrupt")
                        .subscribe(
                                outcome -> {},
                                error ->
                                        log.warn(
                                                "Recording interrupt intent for {} failed: {}",
                                                sessionId,
                                                error.getMessage()));
    }

    @Override
    public void bindMainAgent(HarnessAgent agent) {
        Objects.requireNonNull(agent, "agent");
        mainAgent.set(agent);
        agent.setInterruptListener(intentRecordingListener());
        String id = resolveAgentId(agent);
        agentRegistry.put(id, agent);
        defaultAgentId = id;
    }

    @Override
    public void registerAgent(String agentId, HarnessAgent agent) {
        Objects.requireNonNull(agentId, "agentId");
        Objects.requireNonNull(agent, "agent");
        agent.setInterruptListener(intentRecordingListener());
        agentRegistry.put(agentId, agent);
    }

    /**
     * Returns the agent registered under {@code agentId}, or null if not found. Exposed for
     * introspection (e.g. enumerate an agent's skill repositories).
     */
    public HarnessAgent findAgent(String agentId) {
        if (agentId == null) return null;
        return agentRegistry.get(agentId);
    }

    @Override
    public Mono<Msg> run(MsgContext context, List<Msg> messages) {
        return run(context, messages, null, null);
    }

    @Override
    public Mono<Msg> run(MsgContext context, List<Msg> messages, OutboundAddress outboundAddress) {
        return run(context, messages, outboundAddress, null);
    }

    @Override
    public Mono<Msg> run(
            MsgContext context,
            List<Msg> messages,
            OutboundAddress outboundAddress,
            RuntimeContext callerContext) {
        return run(context, messages, outboundAddress, callerContext, null);
    }

    @Override
    public Mono<Msg> run(
            MsgContext context,
            List<Msg> messages,
            OutboundAddress outboundAddress,
            RuntimeContext callerContext,
            InboundMessage inboundMessage) {
        MsgContext ctx = context != null ? context : MsgContext.defaultContext();
        String gateKey = ctx.canonicalKey();

        String requestedAgentId = ctx.extra() != null ? ctx.extra().get("agentId") : null;
        HarnessAgent ha = resolveAgent(requestedAgentId);
        if (ha == null) {
            return Mono.error(
                    new IllegalStateException(
                            "HarnessGateway.bindMainAgent must be called before run(...)"));
        }

        String sessionId = resolveSessionId(gateKey);

        if (outboundAddress != null) {
            persistRoute(sessionId, outboundAddress);
        }

        RuntimeContext runtimeContext =
                buildRuntimeContext(
                        ctx, outboundAddress, callerContext, inboundMessage, sessionId, gateKey);

        return withGatedTurn(gateKey, () -> ha.call(messages, runtimeContext));
    }

    @Override
    public Flux<AgentEvent> runStream(
            MsgContext context, List<Msg> messages, OutboundAddress outboundAddress) {
        return runStream(context, messages, outboundAddress, null, null);
    }

    @Override
    public Flux<AgentEvent> runStream(
            MsgContext context,
            List<Msg> messages,
            OutboundAddress outboundAddress,
            RuntimeContext callerContext) {
        return runStream(context, messages, outboundAddress, callerContext, null);
    }

    @Override
    public Flux<AgentEvent> runStream(
            MsgContext context,
            List<Msg> messages,
            OutboundAddress outboundAddress,
            RuntimeContext callerContext,
            InboundMessage inboundMessage) {
        MsgContext ctx = context != null ? context : MsgContext.defaultContext();
        String gateKey = ctx.canonicalKey();

        String requestedAgentId = ctx.extra() != null ? ctx.extra().get("agentId") : null;
        HarnessAgent ha = resolveAgent(requestedAgentId);
        if (ha == null) {
            return Flux.error(
                    new IllegalStateException(
                            "HarnessGateway.bindMainAgent must be called before runStream(...)"));
        }

        String sessionId = resolveSessionId(gateKey);

        if (outboundAddress != null) {
            persistRoute(sessionId, outboundAddress);
        }

        RuntimeContext runtimeContext =
                buildRuntimeContext(
                        ctx, outboundAddress, callerContext, inboundMessage, sessionId, gateKey);

        return withGatedStream(gateKey, () -> ha.streamEvents(messages, runtimeContext));
    }

    /**
     * Builds the effective {@link RuntimeContext} for a Gateway turn.
     *
     * <ol>
     *   <li>Start from {@code callerContext} (may be null)
     *   <li>If a {@link ChannelRuntimeContextResolver} is configured and returns non-null, that
     *       value replaces the caller base
     *   <li>Gateway identity fields ({@code sessionId}, {@code userId}, {@code msgContext}, {@code
     *       gateKey}, {@code outboundAddress}) are applied and win on conflict
     * </ol>
     *
     * @param inboundMessage optional inbound envelope (for resolver); may be null
     */
    RuntimeContext buildRuntimeContext(
            MsgContext ctx,
            OutboundAddress outboundAddress,
            RuntimeContext callerContext,
            InboundMessage inboundMessage,
            String sessionId,
            String gateKey) {
        RuntimeContext base = callerContext;
        ChannelRuntimeContextResolver resolver = this.runtimeContextResolver;
        if (resolver != null) {
            ChannelRuntimeContextRequest request =
                    new ChannelRuntimeContextRequest(
                            ctx != null ? ctx.channel() : null,
                            inboundMessage,
                            ctx,
                            outboundAddress,
                            callerContext);
            RuntimeContext resolved = resolver.resolve(request);
            if (resolved != null) {
                base = resolved;
            }
        }

        RuntimeContext.Builder rtcBuilder = RuntimeContext.builder(base).sessionId(sessionId);
        if (ctx != null) {
            rtcBuilder.put("msgContext", ctx);
        }
        if (gateKey != null) {
            rtcBuilder.put(CancelAwareExecutionHost.GATE_KEY_CONTEXT_KEY, gateKey);
        }
        if (outboundAddress != null) {
            rtcBuilder.put("outboundAddress", outboundAddress);
        }
        if (ctx != null && ctx.userId() != null && !ctx.userId().isBlank()) {
            rtcBuilder.userId(ctx.userId());
        }
        installCancelCoordination(rtcBuilder, base);
        return rtcBuilder.build();
    }

    /**
     * Adds the per-turn cancel wiring to a context: the store the turn reads its cancel intent from,
     * and the host that reads it at every boundary. An existing host is decorated, not replaced, so
     * a durable execution host keeps its own behaviour.
     */
    private void installCancelCoordination(RuntimeContext.Builder builder, RuntimeContext base) {
        builder.put(CancelIntentStore.class, cancelIntentStore);
        AgentExecutionHost existing = base == null ? null : base.get(AgentExecutionHost.class);
        if (existing instanceof CancelAwareExecutionHost aware) {
            builder.put(AgentExecutionHost.class, aware);
            return;
        }
        builder.put(
                AgentExecutionHost.class,
                new CancelAwareExecutionHost(cancelIntentStore, existing));
    }

    /**
     * Delivers proactive outbound messages through the channel manager using the session's last
     * recorded outbound address. Returns false if no route or no channel manager is available.
     */
    public boolean deliverToSession(String sessionId, List<Msg> messages) {
        if (channelManager == null || sessionId == null || messages == null || messages.isEmpty()) {
            return false;
        }
        OutboundAddress target = resolveRoute(sessionId);
        if (target == null) {
            log.debug("Cannot deliver to session {}: no outbound address recorded", sessionId);
            return false;
        }
        channelManager.deliver(target, messages);
        return true;
    }

    // -----------------------------------------------------------------
    //  Exposed subagent routing
    // -----------------------------------------------------------------

    private record ExposedSession(
            String subagentId,
            String agentId,
            String sessionId,
            String userId,
            Agent agent,
            OutboundAddress replyTo) {}

    /**
     * Exposes a spawned subagent as a user-addressable entry point. Returns the assigned
     * subagentId.
     *
     * @param agentId the subagent type identifier
     * @param sessionId the session id assigned to the subagent
     * @param agent the agent instance
     * @param replyTo the outbound address for delivering replies; may be null
     * @return the subagentId handle for direct addressing
     */
    public String exposeSubagent(
            String agentId, String sessionId, Agent agent, OutboundAddress replyTo) {
        return exposeSubagent(agentId, sessionId, agent, replyTo, null);
    }

    /**
     * Exposes a subagent with the trusted caller identity used for cold materialization.
     *
     * @param userId the parent invocation's user identity; null preserves anonymous exposure
     */
    public String exposeSubagent(
            String agentId, String sessionId, Agent agent, OutboundAddress replyTo, String userId) {
        Objects.requireNonNull(agent, "agent");
        String subagentId = "sub-" + UUID.randomUUID().toString().substring(0, 8);
        exposedSessions.put(
                subagentId,
                new ExposedSession(subagentId, agentId, sessionId, userId, agent, replyTo));
        try {
            subagentRegistry.register(
                    new SubagentRecord(
                            subagentId, agentId, sessionId, userId, null, Instant.now(), null));
        } catch (RuntimeException e) {
            log.warn(
                    "Failed to persist exposed-subagent record {}: {}", subagentId, e.getMessage());
        }
        log.debug(
                "Exposed subagent agentId={} sessionId={} as subagentId={}",
                agentId,
                sessionId,
                subagentId);
        return subagentId;
    }

    /** Revokes a previously exposed subagent, removing it from the live cache and the registry. */
    public void revokeSubagent(String subagentId) {
        if (subagentId != null) {
            exposedSessions.remove(subagentId);
            try {
                subagentRegistry.revoke(subagentId);
            } catch (RuntimeException e) {
                log.debug("Registry revoke failed for {}: {}", subagentId, e.getMessage());
            }
        }
    }

    /**
     * Revokes every public handle routed to the given child session.
     *
     * @param sessionId the child session whose exposed handles should be revoked
     * @return whether a live handle or durable exposure record was revoked
     */
    public boolean revokeSubagentsBySession(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        boolean revokedLive =
                exposedSessions.values().removeIf(s -> sessionId.equals(s.sessionId()));
        try {
            return subagentRegistry.revokeBySessionId(sessionId) || revokedLive;
        } catch (RuntimeException e) {
            log.warn(
                    "Failed to revoke durable exposed subagents for session {}: {}",
                    sessionId,
                    e.getMessage());
            return revokedLive;
        }
    }

    /**
     * Installs the durable {@link SubagentRegistry}. Called during gateway wiring; defaults to an
     * in-memory registry when not set.
     */
    public void setSubagentRegistry(SubagentRegistry registry) {
        if (registry != null) {
            this.subagentRegistry = registry;
        }
    }

    /**
     * Installs the {@link SubagentMaterializer} used to rebuild subagents that are not present in
     * the local live cache (cross-node / post-restart recovery).
     */
    public void setSubagentMaterializer(SubagentMaterializer materializer) {
        this.subagentMaterializer = materializer;
    }

    /**
     * Installs the {@link BaseStore} used to persist session routing metadata across nodes.
     * Called during gateway wiring when a distributed store is configured.
     */
    public void setBaseStore(BaseStore store) {
        this.baseStore = store;
    }

    /**
     * Wires every piece this gateway needs in order to work across instances, over one store.
     *
     * <p>Three things have to agree, and each one fails quietly on its own:
     *
     * <ul>
     *   <li><b>session routing</b> ({@link #setBaseStore}) — the mapping from an external session
     *       id to its canonical gate key. Without it, a stop that lands on another instance cannot
     *       resolve the same key the owning turn uses, so it writes an intent nobody reads;
     *   <li><b>cancel intents</b> ({@link #setCancelIntentStore}) — without a shared store a stop
     *       only reaches the instance that received it;
     *   <li><b>turn ownership</b> ({@link #setSessionTurnGate}) — without a shared gate two replicas
     *       can run the same session concurrently, and {@code awaitStopped} can never answer
     *       {@code run_gone} because it only sees this instance.
     * </ul>
     *
     * <p>Call it before the gateway starts serving traffic. All replicas must point at the same
     * underlying backend — not merely an equivalent one — and that backend must support
     * compare-and-set, which {@link StoreBackedSessionTurnGate} enforces by refusing to construct
     * otherwise: a lease two writers can both take is not a lock.
     *
     * <p>This covers turns driven through the gateway. A deployment that <em>also</em> calls {@code
     * HarnessAgent.call(...)} directly needs {@code agent.setCancelIntentStore(store)} as well,
     * because those calls never pass through the gateway.
     *
     * @param store shared versioned store, typically the same one backing the agent's workspace
     */
    public void enableClusterCoordination(BaseStore store) {
        Objects.requireNonNull(store, "store");
        setBaseStore(store);
        setCancelIntentStore(new StoreBackedCancelIntentStore(store));
        setSessionTurnGate(new StoreBackedSessionTurnGate(store));
    }

    /**
     * Installs the {@link SessionTurnGate} used to serialize concurrent turns per session. Defaults
     * to {@link LocalSessionTurnGate} when not set.
     *
     * <p>A multi-instance deployment should install {@link StoreBackedSessionTurnGate} over the same
     * store the rest of the gateway uses. Two things depend on it: a second replica then cannot
     * start a turn another one is already running, and {@code awaitStopped} may answer {@code
     * run_gone} — with a process-local gate it can only see this instance and refuses to translate
     * "idle here" into "stopped".
     *
     * @param gate turn gate implementation; ignored when {@code null}
     */
    public void setSessionTurnGate(SessionTurnGate gate) {
        if (gate != null) {
            this.sessionTurnGate = gate;
        }
    }

    /** Returns the gate currently deciding which turns may run. */
    public SessionTurnGate getSessionTurnGate() {
        return sessionTurnGate;
    }

    /**
     * Resolves an exposed subagent to a runnable session: returns the cached live session when
     * present, otherwise rebuilds it from the durable registry via the configured
     * {@link SubagentMaterializer}. Returns {@code null} when the handle is unknown / expired or
     * cannot be re-materialized.
     */
    private ExposedSession resolveExposed(String subagentId) {
        ExposedSession live = exposedSessions.get(subagentId);
        if (live != null) {
            return live;
        }
        SubagentMaterializer materializer = this.subagentMaterializer;
        if (materializer == null) {
            return null;
        }
        Optional<SubagentRecord> recordOpt = subagentRegistry.find(subagentId);
        if (recordOpt.isEmpty()) {
            return null;
        }
        SubagentRecord record = recordOpt.get();
        RuntimeContext.Builder rcb = RuntimeContext.builder().sessionId(record.sessionId());
        if (record.userId() != null && !record.userId().isBlank()) {
            rcb.userId(record.userId());
        }
        Optional<Agent> agentOpt = materializer.materialize(record.agentId(), rcb.build());
        if (agentOpt.isEmpty()) {
            log.warn(
                    "Cannot re-materialize exposed subagent {} (agentId={}): unknown type",
                    subagentId,
                    record.agentId());
            return null;
        }
        ExposedSession rebuilt =
                new ExposedSession(
                        record.subagentId(),
                        record.agentId(),
                        record.sessionId(),
                        record.userId(),
                        agentOpt.get(),
                        null);
        exposedSessions.putIfAbsent(subagentId, rebuilt);
        return exposedSessions.get(subagentId);
    }

    @Override
    public Mono<Msg> runSubagent(String subagentId, List<Msg> messages) {
        ExposedSession session = resolveExposed(subagentId);
        if (session == null) {
            return Mono.error(new IllegalArgumentException("Unknown subagentId: " + subagentId));
        }

        RuntimeContext rtc = exposedRuntimeContext(session);
        String gateKey = "subagent:" + subagentId;

        return withGatedTurn(gateKey, () -> invokeExposedAgent(session.agent(), messages, rtc))
                .doOnNext(
                        reply -> {
                            if (channelManager != null
                                    && session.replyTo() != null
                                    && reply != null) {
                                channelManager.deliver(session.replyTo(), List.of(reply));
                            }
                        });
    }

    private Mono<Msg> invokeExposedAgent(Agent agent, List<Msg> messages, RuntimeContext ctx) {
        if (agent instanceof HarnessAgent ha) {
            return ha.call(messages, ctx);
        }
        if (agent instanceof ReActAgent ra) {
            return ra.call(messages, ctx);
        }
        return agent.call(messages);
    }

    /**
     * Builds the {@link RuntimeContext} for a turn addressed to an exposed subagent. Carries the
     * subagent's session id together with the owning user id captured at exposure time, so the
     * turn loads and stores state from the same {@code (userId, sessionId)} slot as the original
     * run — mirroring the {@link #runWakeup(String, String)} contract. A blank user id preserves
     * the legacy anonymous behavior.
     */
    private static RuntimeContext exposedRuntimeContext(ExposedSession session) {
        RuntimeContext.Builder rtcBuilder = RuntimeContext.builder().sessionId(session.sessionId());
        if (session.userId() != null && !session.userId().isBlank()) {
            rtcBuilder.userId(session.userId());
        }
        return rtcBuilder.build();
    }

    // -----------------------------------------------------------------
    //  Internal
    // -----------------------------------------------------------------

    private HarnessAgent resolveAgent(String agentId) {
        if (agentId != null && agentRegistry.containsKey(agentId)) {
            return agentRegistry.get(agentId);
        }
        HarnessAgent def = mainAgent.get();
        if (def != null) {
            return def;
        }
        return defaultAgentId != null ? agentRegistry.get(defaultAgentId) : null;
    }

    private static String resolveAgentId(HarnessAgent ha) {
        String id = ha != null ? ha.getAgentId() : null;
        return (id != null && !id.isBlank()) ? id : "main";
    }

    private static String generateSessionId(String gateKey) {
        return "gw-" + SessionIdUtils.deterministicHash(gateKey);
    }

    @Override
    public Flux<AgentEvent> runSubagentStream(String subagentId, List<Msg> messages) {
        ExposedSession session = resolveExposed(subagentId);
        if (session == null) {
            return Flux.error(new IllegalArgumentException("Unknown subagentId: " + subagentId));
        }

        RuntimeContext rtc = exposedRuntimeContext(session);
        String gateKey = "subagent:" + subagentId;

        return withGatedStream(gateKey, () -> streamExposedAgent(session.agent(), messages, rtc));
    }

    private Flux<AgentEvent> streamExposedAgent(
            Agent agent, List<Msg> messages, RuntimeContext ctx) {
        if (agent instanceof HarnessAgent ha) {
            return ha.streamEvents(messages, ctx);
        }
        if (agent instanceof ReActAgent ra) {
            return ra.streamEvents(messages, ctx);
        }
        return Flux.error(
                new UnsupportedOperationException(
                        "Agent type "
                                + agent.getClass().getName()
                                + " does not support streaming"));
    }

    // ------------------------------------------------------------------
    //  Session helpers
    // ------------------------------------------------------------------

    private String resolveSessionId(String gateKey) {
        String sessionId = generateSessionId(gateKey);
        String previous = sessionToGateKey.put(sessionId, gateKey);
        if (previous == null || !previous.equals(gateKey)) {
            persistSessionGateKey(sessionId, gateKey);
        }
        return sessionId;
    }

    /**
     * Adopts an externally allocated session id so {@link #runWakeup(String, String)} can resolve
     * it.
     *
     * @param sessionId external session id assigned by the host application
     * @param gateKey stable gate key (e.g. {@code team:{teamName}:{role}})
     */
    public void registerExternalSession(String sessionId, String gateKey) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId required");
        }
        if (gateKey == null || gateKey.isBlank()) {
            throw new IllegalArgumentException("gateKey required");
        }
        sessionToGateKey.put(sessionId, gateKey);
        persistSessionGateKey(sessionId, gateKey);
    }

    /**
     * Returns {@code true} when the given session is currently inside a gated turn (a run is in
     * progress). Used by {@link WakeupDispatcher} to skip sessions that will naturally drain their
     * inbox on the current reasoning step.
     */
    public boolean isSessionRunning(String sessionId) {
        String gateKey = resolveSessionGateKey(sessionId);
        return gateKey != null && sessionTurnGate.isRunning(gateKey);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link #runWakeup(String, String)} with a {@code null} user id.
     *
     * @deprecated use {@link #runWakeup(String, String)} so the wakeup-driven round loads agent
     *     state from the correct {@code (userId, sessionId)} slot. This overload preserves legacy
     *     anonymous-wakeup behavior.
     */
    @Deprecated
    @Override
    public Mono<Msg> runWakeup(String sessionId) {
        return runWakeup(null, sessionId);
    }

    /**
     * Triggers a wakeup-driven run for an idle session, propagating the owning user id when
     * present. Called by {@link WakeupDispatcher} when a background task completes or a team
     * message arrives. The agent starts a reasoning round with no user input; {@link
     * io.agentscope.harness.agent.middleware.InboxMiddleware} drains the inbox and injects the
     * pending results as context.
     *
     * <p>When {@code userId} is non-blank it is set on the {@link RuntimeContext}, so the agent
     * loads state from the same {@code (userId, sessionId)} slot as the original user-driven run
     * — matching {@code runStream}. A blank or null user id preserves the legacy anonymous
     * behavior.
     *
     * @param userId the owning user id carried by the wakeup entry; may be {@code null} or blank
     * @param sessionId the session to wake up
     * @return the agent's response, or {@link Mono#empty()} if the session is unknown
     */
    @Override
    public Mono<Msg> runWakeup(String userId, String sessionId) {
        String gateKey = resolveSessionGateKey(sessionId);
        if (gateKey == null) {
            log.debug("runWakeup: unknown sessionId={}, skipping", sessionId);
            return Mono.empty();
        }
        HarnessAgent ha = resolveAgent(null);
        if (ha == null) {
            return Mono.empty();
        }
        RuntimeContext.Builder rtcBuilder =
                RuntimeContext.builder()
                        .sessionId(sessionId)
                        .put(CancelAwareExecutionHost.GATE_KEY_CONTEXT_KEY, gateKey)
                        .put("outboundAddress", resolveRoute(sessionId));
        if (userId != null && !userId.isBlank()) {
            rtcBuilder.userId(userId);
        }
        installCancelCoordination(rtcBuilder, null);
        RuntimeContext rtc = rtcBuilder.build();

        if (messageBus == null) {
            return withGatedTurn(gateKey, () -> ha.call(List.of(), rtc));
        }

        return withGatedTurn(
                gateKey,
                () ->
                        ha.streamEvents(List.of(), rtc)
                                .doOnNext(event -> publishEventToSession(sessionId, event))
                                .filter(e -> e instanceof AgentResultEvent)
                                .cast(AgentResultEvent.class)
                                .map(AgentResultEvent::getResult)
                                .last());
    }

    private void publishEventToSession(String sessionId, AgentEvent event) {
        Mono.defer(
                        () -> {
                            Map<String, Object> payload =
                                    JsonUtils.getJsonCodec()
                                            .convertValue(event, new TypeReference<>() {});
                            return messageBus.sessionPublishEvent(sessionId, payload);
                        })
                .subscribe(
                        null,
                        // Backend and serialization errors can echo the event payload.
                        error ->
                                log.warn(
                                        "Failed to publish event {} to session {} ({})",
                                        event.getId(),
                                        sessionId,
                                        error.getClass().getName()));
    }

    // ------------------------------------------------------------------
    //  Turn serialization
    // ------------------------------------------------------------------

    private Mono<Msg> withGatedTurn(String gateKey, Supplier<Mono<Msg>> turn) {
        return Mono.defer(
                        () -> {
                            TurnLease lease;
                            try {
                                lease = sessionTurnGate.acquire(gateKey);
                            } catch (TurnBusyException e) {
                                log.debug("Turn for {} is busy ({})", gateKey, e.getMessage());
                                return Mono.error(e);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return Mono.error(new IllegalStateException(e));
                            }
                            // Lease ownership belongs to this subscription, including cancellation.
                            // A new turn discards intents left by earlier turns, but only those: a
                            // cancel that arrives after this point is aimed at this turn and must
                            // survive. A plain clear would erase a stop that raced with the start,
                            // and the turn would then run as if nobody had asked it to stop.
                            Instant turnStartedAt = Instant.now();
                            return cancelIntentStore
                                    .clearBefore(gateKey, turnStartedAt)
                                    .onErrorResume(
                                            e -> {
                                                // Leaving a stale intent kills the next turn, so a
                                                // silent failure here is worse than a noisy one.
                                                log.warn(
                                                        "Could not clear stale cancel intent for"
                                                                + " {}: {}",
                                                        gateKey,
                                                        e.getMessage());
                                                return Mono.empty();
                                            })
                                    .then(Mono.defer(turn))
                                    .doFinally(sig -> lease.close());
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private Flux<AgentEvent> withGatedStream(String gateKey, Supplier<Flux<AgentEvent>> stream) {
        return Flux.defer(
                        () -> {
                            TurnLease lease;
                            try {
                                lease = sessionTurnGate.acquire(gateKey);
                            } catch (TurnBusyException e) {
                                log.debug("Stream for {} is busy ({})", gateKey, e.getMessage());
                                return Flux.error(e);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return Flux.error(new IllegalStateException(e));
                            }
                            // Same fence as the non-streaming path: a stop filed after this point
                            // belongs to this stream and must not be discarded by the cleanup.
                            Instant turnStartedAt = Instant.now();
                            return cancelIntentStore
                                    .clearBefore(gateKey, turnStartedAt)
                                    .onErrorResume(
                                            e -> {
                                                log.warn(
                                                        "Could not clear stale cancel intent for"
                                                                + " {}: {}",
                                                        gateKey,
                                                        e.getMessage());
                                                return Mono.empty();
                                            })
                                    .thenMany(Flux.defer(stream))
                                    .doFinally(sig -> lease.close());
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    // ------------------------------------------------------------------
    //  Route persistence (local cache + optional BaseStore)
    // ------------------------------------------------------------------

    private String resolveSessionGateKey(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        String gateKey = sessionToGateKey.get(sessionId);
        if (gateKey != null) {
            return gateKey;
        }
        BaseStore store = this.baseStore;
        if (store == null) {
            return null;
        }
        try {
            StoreItem item = store.get(SESSION_NAMESPACE, sessionId);
            if (item == null || item.value() == null) {
                return null;
            }
            Object value = item.value().get("gateKey");
            if (value == null) {
                return null;
            }
            gateKey = String.valueOf(value);
            sessionToGateKey.put(sessionId, gateKey);
            return gateKey;
        } catch (RuntimeException e) {
            log.debug(
                    "Failed to load session gate key for {} from store: {}",
                    sessionId,
                    e.getMessage());
            return null;
        }
    }

    private OutboundAddress resolveRoute(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        OutboundAddress route = lastRouteBySession.get(sessionId);
        if (route != null) {
            return route;
        }
        BaseStore store = this.baseStore;
        if (store == null) {
            return null;
        }
        try {
            StoreItem item = store.get(ROUTE_NAMESPACE, sessionId);
            if (item == null || item.value() == null) {
                return null;
            }
            route = OutboundAddress.fromMap(item.value());
            if (route != null) {
                lastRouteBySession.put(sessionId, route);
            }
            return route;
        } catch (RuntimeException e) {
            log.debug(
                    "Failed to load outbound route for {} from store: {}",
                    sessionId,
                    e.getMessage());
            return null;
        }
    }

    private void persistSessionGateKey(String sessionId, String gateKey) {
        if (sessionId == null || gateKey == null) {
            return;
        }
        BaseStore store = this.baseStore;
        if (store == null) {
            return;
        }
        try {
            Map<String, Object> value = new HashMap<>();
            value.put("gateKey", gateKey);
            store.put(SESSION_NAMESPACE, sessionId, value);
        } catch (RuntimeException e) {
            log.warn("Failed to persist session gate key for {}: {}", sessionId, e.getMessage());
        }
    }

    private void persistRoute(String sessionId, OutboundAddress outboundAddress) {
        lastRouteBySession.put(sessionId, outboundAddress);
        BaseStore store = this.baseStore;
        if (store == null || outboundAddress == null) {
            return;
        }
        try {
            store.put(ROUTE_NAMESPACE, sessionId, outboundAddress.toMap());
        } catch (RuntimeException e) {
            log.warn("Failed to persist outbound route for {}: {}", sessionId, e.getMessage());
        }
    }
}
