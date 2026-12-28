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
package io.agentscope.durable.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableThread;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.RemoteJobProgress;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.store.RecordStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Runs a Durable child Turn through another deployment's public user API. */
public final class RemoteSubagentAdapter implements HarnessAdapter {
    public static final String STATE_VERSION = "remote-subagent.v1";
    private static final String REMOTE_DEFINITION = "x.remote-subagent.definition";
    private static final String POLL = "remote-subagent";
    private static final Set<String> OPERATIONS =
            Set.of(
                    "createSession",
                    "getSession",
                    "getThread",
                    "submit",
                    "getTurn",
                    "control",
                    "events",
                    "snapshot");

    private final DurableRuntime remote;
    private final String endpointId;
    private final String namespace;
    private final String definition;
    private final ThreadBinding binding;
    private final long pollMillis;
    private final RecordStore webhookRoutes;
    private final boolean ownsRemote;

    /**
     * Use a separate, API-only Runtime for the remote deployment. Keep the endpoint ID and
     * binding stable across execution hosts. The caller owns the remote Runtime lifecycle.
     */
    public RemoteSubagentAdapter(
            DurableRuntime remote,
            String endpointId,
            String namespace,
            String definition,
            ThreadBinding binding,
            Duration pollInterval) {
        this(
                remote,
                endpointId,
                namespace,
                definition,
                Objects.requireNonNull(binding),
                pollInterval,
                null,
                false);
    }

    /** Use the remote server's immutable primary Thread binding at admission. The host owns the client. */
    public RemoteSubagentAdapter(
            DurableRuntime remote,
            String endpointId,
            String namespace,
            String definition,
            Duration pollInterval) {
        this(remote, endpointId, namespace, definition, pollInterval, null);
    }

    /** Register wakeup routes in the host's shared store when a signed webhook receiver is enabled. */
    public RemoteSubagentAdapter(
            DurableRuntime remote,
            String endpointId,
            String namespace,
            String definition,
            Duration pollInterval,
            RecordStore webhookRoutes) {
        this(remote, endpointId, namespace, definition, null, pollInterval, webhookRoutes, false);
    }

    private RemoteSubagentAdapter(
            DurableRuntime remote,
            String endpointId,
            String namespace,
            String definition,
            ThreadBinding binding,
            Duration pollInterval,
            RecordStore webhookRoutes,
            boolean ownsRemote) {
        this.remote = Objects.requireNonNull(remote);
        this.endpointId = DurableJson.text(endpointId, "endpointId");
        this.namespace = DurableJson.text(namespace, "namespace");
        this.definition = DurableJson.text(definition, "definition");
        this.binding = binding;
        this.pollMillis = pollInterval.toMillis();
        this.webhookRoutes = webhookRoutes;
        this.ownsRemote = ownsRemote;
        if (pollMillis < 1)
            throw new IllegalArgumentException("Positive polling interval required");
    }

    /** A host-owned registration that can be loaded from configuration. Auth is supplied by the host. */
    public record Config(
            String endpointId,
            URI api,
            String namespace,
            String definition,
            ThreadBinding remoteBinding,
            String harness,
            String version,
            long timeoutMillis,
            long pollMillis) {
        public Config {
            DurableJson.text(endpointId, "endpointId");
            DurableJson.text(namespace, "namespace");
            DurableJson.text(definition, "definition");
            Objects.requireNonNull(remoteBinding, "remoteBinding");
            new ThreadBinding(harness, version, STATE_VERSION);
            if (api == null
                    || (!"https".equalsIgnoreCase(api.getScheme())
                            && !"http".equalsIgnoreCase(api.getScheme()))
                    || api.getHost() == null
                    || api.getUserInfo() != null
                    || api.getFragment() != null)
                throw new IllegalArgumentException("A remote HTTP(S) API URI is required");
            if (timeoutMillis < 1 || pollMillis < 1)
                throw new IllegalArgumentException("Positive remote timeouts required");
        }

        public ThreadBinding register(
                DurableRuntime.Builder parent,
                HttpClient client,
                Consumer<HttpRequest.Builder> authenticate,
                RecordStore webhookRoutes) {
            Objects.requireNonNull(parent);
            var transport =
                    new DurableHttp(
                            api,
                            Objects.requireNonNull(client),
                            Duration.ofMillis(timeoutMillis),
                            Objects.requireNonNull(authenticate));
            var remote = DurableRuntime.builder().transport(transport).build();
            parent.harness(
                    harness,
                    version,
                    new RemoteSubagentAdapter(
                            remote,
                            endpointId,
                            namespace,
                            definition,
                            remoteBinding,
                            Duration.ofMillis(pollMillis),
                            webhookRoutes,
                            true));
            return new ThreadBinding(harness, version, STATE_VERSION);
        }
    }

    @Override
    public void close() {
        if (ownsRemote) remote.close();
    }

    private record State(
            String target,
            @JsonInclude(JsonInclude.Include.NON_NULL) ThreadBinding admittedBinding,
            SessionKey session,
            String localTurnId,
            String remoteThreadId,
            String remoteTurnId,
            String cursor,
            Map<String, JsonNode> interactions,
            List<RemoteControl> controls,
            RemoteJobProgress progress) {
        State dispatch(String threadId, ThreadBinding resolved) {
            return new State(
                    target,
                    resolved,
                    session,
                    localTurnId,
                    threadId,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    null);
        }

        State admitted(String remoteId) {
            return new State(
                    target,
                    admittedBinding,
                    session,
                    localTurnId,
                    remoteThreadId,
                    remoteId,
                    null,
                    Map.of(),
                    List.of(),
                    null);
        }

        State observed(String nextCursor, Map<String, JsonNode> pending, TurnStatus status) {
            return new State(
                    target,
                    admittedBinding,
                    session,
                    localTurnId,
                    remoteThreadId,
                    remoteTurnId,
                    nextCursor,
                    pending,
                    List.of(),
                    new RemoteJobProgress(
                            new ThreadKey(session, remoteThreadId), remoteTurnId, status, true));
        }

        State unconfirmed() {
            if (progress == null || !progress.confirmed()) return this;
            return withProgress(
                    new RemoteJobProgress(
                            progress.thread(), progress.turnId(), progress.status(), false));
        }

        State withProgress(RemoteJobProgress latest) {
            return new State(
                    target,
                    admittedBinding,
                    session,
                    localTurnId,
                    remoteThreadId,
                    remoteTurnId,
                    cursor,
                    interactions,
                    controls,
                    latest);
        }

        State withControls(List<RemoteControl> signals) {
            return new State(
                    target,
                    admittedBinding,
                    session,
                    localTurnId,
                    remoteThreadId,
                    remoteTurnId,
                    cursor,
                    interactions,
                    signals,
                    progress);
        }
    }

    private record RemoteControl(Signal signal, String interactionId) {}

    private record Observation(TurnView turn, String cursor, Map<String, JsonNode> interactions) {
        Map<String, JsonNode> pending() {
            var pending = new TreeMap<String, JsonNode>();
            if (!turn.status().terminal()) {
                interactions.forEach(
                        (id, value) -> {
                            if ("pending".equals(value.path("status").asText()))
                                pending.put(id, value);
                        });
            }
            return pending;
        }
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(
                binding == null ? "remote-subagent.resolved.v1" : STATE_VERSION,
                RecoveryBoundary.CHECKPOINT,
                EventDelivery.COMPLETED,
                false,
                List.of("text", "image", "audio", "video"),
                new Features(true, false));
    }

    @Override
    public boolean supportsDelegationPolicy() {
        return true;
    }

    @Override
    public void execute(HarnessContext context) {
        var frame = context.frame();
        var state = state(frame);
        if (state == null || !frame.turn().turnId().equals(state.localTurnId())) {
            var intent =
                    new State(
                            target(),
                            state == null ? null : state.admittedBinding(),
                            session(frame),
                            frame.turn().turnId(),
                            null,
                            null,
                            null,
                            Map.of(),
                            List.of(),
                            null);
            if (!commit(
                    context,
                    frame,
                    intent,
                    TurnStatus.RUNNING,
                    null,
                    List.of(),
                    List.of(),
                    null,
                    null)) return;
            frame = context.frame();
            state = intent;
        }
        if (context.draining() || frame.turn().cancellationRequested()) return;

        DurableTurn turn;
        try {
            DurableThread thread;
            if (state.remoteThreadId() == null) {
                thread = createRemoteThread(state.session(), frame.delegationPolicy());
                var resolved = thread.view().definition().binding();
                var expected = binding != null ? binding : state.admittedBinding();
                if (expected != null && !expected.equals(resolved))
                    throw new DurableException(
                            DurableException.Code.INCOMPATIBLE,
                            "Remote subagent definition binding changed");
                var dispatch =
                        state.dispatch(thread.key().threadId(), binding == null ? resolved : null);
                if (!commit(
                        context,
                        frame,
                        dispatch,
                        TurnStatus.RUNNING,
                        null,
                        List.of(),
                        List.of(),
                        null,
                        null)) return;
                frame = context.frame();
                state = dispatch;
                if (context.draining() || frame.turn().cancellationRequested()) return;
            } else {
                thread = remote.getSession(state.session()).getThread(state.remoteThreadId());
            }
            turn = remoteTurn(thread, frame, state);
            if (webhookRoutes != null && state.remoteTurnId() == null) {
                RemoteSubagentWebhookHandler.register(
                        webhookRoutes,
                        endpointId,
                        turn.threadKey(),
                        turn.turnId(),
                        frame.definition().key(),
                        frame.turn().turnId());
            }
        } catch (DurableException error) {
            if (!retryRemote(error, state)) throw error;
            waitForRemote(context, frame, state, state.unconfirmed(), new ArrayList<>());
            return;
        }
        if (state.remoteTurnId() == null) {
            var admitted = state.admitted(turn.turnId());
            if (!commit(
                    context,
                    frame,
                    admitted,
                    TurnStatus.RUNNING,
                    null,
                    List.of(),
                    List.of(admissionEvent(admitted)),
                    null,
                    null)) return;
            frame = context.frame();
            state = admitted;
        }
        if (context.draining() || frame.turn().cancellationRequested()) return;

        Observation observation;
        List<EventInput> events;
        try {
            events = deliverControls(state, turn);
            observation = observe(state, turn);
        } catch (DurableException error) {
            if (!retryRemote(error, state)) throw error;
            waitForRemote(context, frame, state, state.unconfirmed(), new ArrayList<>());
            return;
        }
        var controls = controls(frame, state, observation.turn().status());
        var next =
                state.observed(
                        observation.cursor(), observation.pending(), observation.turn().status());
        events.addAll(interactionChanges(state, next, observation));
        if (!controls.isEmpty()) {
            addProgress(frame, state, next, events);
            commit(
                    context,
                    frame,
                    next.withControls(controls),
                    TurnStatus.RUNNING,
                    null,
                    controls.stream().map(control -> control.signal().id()).toList(),
                    events,
                    null,
                    null);
            return;
        }
        if (observation.turn().status().terminal()) {
            var outcome = observation.turn();
            boolean converted = outcome.status() == TurnStatus.CONVERTED;
            events.add(outcomeEvent(state, outcome));
            addProgress(frame, state, next, events);
            commit(
                    context,
                    frame,
                    next,
                    converted ? TurnStatus.FAILED : outcome.status(),
                    null,
                    List.of(),
                    events,
                    outcome.output(),
                    converted ? "Remote Turn was converted into an input" : outcome.error());
            return;
        }
        waitForRemote(context, frame, state, next, events);
    }

    @Override
    public void settle(HarnessContext context, TurnStatus status, String error) throws Exception {
        var frame = context.frame();
        var state = state(frame);
        if (state == null
                || state.remoteThreadId() == null
                || !frame.turn().turnId().equals(state.localTurnId())) {
            HarnessAdapter.super.settle(context, status, error);
            return;
        }
        try {
            var thread = remote.getSession(state.session()).getThread(state.remoteThreadId());
            var turn = remoteTurn(thread, frame, state);
            turn.cancel("cancel:" + state.localTurnId());
            var observed = turn.status();
            if (!observed.status().terminal()) {
                var admitted = state.remoteTurnId() == null ? state.admitted(turn.turnId()) : state;
                recordSettlementProgress(
                        context,
                        frame,
                        state,
                        admitted.withProgress(
                                new RemoteJobProgress(
                                        turn.threadKey(), turn.turnId(), observed.status(), true)));
                return;
            }
            var observation = snapshot(turn);
            var terminal =
                    state.admitted(turn.turnId())
                            .observed(observation.cursor(), Map.of(), observation.turn().status());
            var events = interactionChanges(state, terminal, observation);
            addProgress(frame, state, terminal, events);
            if (state.remoteTurnId() == null) events.add(admissionEvent(terminal));
            events.add(outcomeEvent(terminal, observation.turn()));
            commit(context, frame, terminal, status, null, List.of(), events, null, error);
        } catch (DurableException uncertain) {
            // A failed exchange never establishes that the remote work is stopped.
            if (!retryRemote(uncertain, state)) throw uncertain;
            recordSettlementProgress(context, frame, state, state.unconfirmed());
        }
    }

    private void recordSettlementProgress(
            HarnessContext context, Frame frame, State old, State next) {
        var events = new ArrayList<EventInput>();
        if (old.remoteTurnId() == null && next.remoteTurnId() != null)
            events.add(admissionEvent(next));
        addProgress(frame, old, next, events);
        if (!events.isEmpty())
            commit(context, frame, next, TurnStatus.RUNNING, null, List.of(), events, null, null);
    }

    private State state(Frame frame) {
        if (frame.checkpoint().isNull()) return null;
        var state = DurableJson.convert(frame.checkpoint(), State.class);
        if (!target().equals(state.target()) || !session(frame).equals(state.session()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Remote subagent checkpoint belongs to another endpoint or Thread");
        return state;
    }

    private String target() {
        return binding == null
                ? DurableJson.hash(List.of(endpointId, namespace, definition))
                : DurableJson.hash(List.of(endpointId, namespace, definition, binding));
    }

    private SessionKey session(Frame frame) {
        return new SessionKey(
                namespace,
                "job_" + DurableJson.hash(List.of(endpointId, frame.definition().key())));
    }

    private DurableThread createRemoteThread(SessionKey key, DelegationPolicy policy) {
        try {
            return primaryThread(remote.getSession(key), policy);
        } catch (DurableException error) {
            if (error.code() != DurableException.Code.NOT_FOUND) throw error;
        }
        var capabilities = remote.capabilities();
        if (!DurableProtocol.VERSION.equals(capabilities.path("protocolVersion").asText())
                || OPERATIONS.stream()
                        .anyMatch(
                                operation -> !contains(capabilities.path("operations"), operation)))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Remote subagent service lacks the required public operations");
        var metadata = new TreeMap<String, Object>();
        if (binding == null) metadata.put(REMOTE_DEFINITION, definition);
        if (policy != null) metadata.put(DelegationPolicy.SESSION_METADATA_KEY, policy);
        return primaryThread(
                remote.createSession(
                        key, definition, DurableJson.value(metadata.isEmpty() ? null : metadata)),
                policy);
    }

    private DurableThread primaryThread(DurableSession session, DelegationPolicy policy) {
        var view = session.view();
        var metadata = DurableJson.copy(view.metadata());
        if (binding == null && !definition.equals(metadata.path(REMOTE_DEFINITION).asText()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Remote Session belongs to a different subagent definition");
        var encoded = metadata.get(DelegationPolicy.SESSION_METADATA_KEY);
        if (!Objects.equals(encoded, policy == null ? null : DurableJson.value(policy)))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Remote Session does not carry the effective delegation policy");
        return session.getThread(view.primaryThreadId());
    }

    private static DurableTurn remoteTurn(DurableThread thread, Frame frame, State state) {
        return state.remoteTurnId() == null
                ? thread.submit(
                        "submit:" + state.localTurnId(),
                        DurableJson.convert(frame.input(), Input.class))
                : thread.getTurn(state.remoteTurnId());
    }

    private static boolean retryRemote(DurableException error, State state) {
        return error.code() == DurableException.Code.UNAVAILABLE
                || (state.remoteThreadId() != null
                        && error.code() == DurableException.Code.NOT_FOUND);
    }

    private static boolean contains(JsonNode values, String target) {
        for (var value : values) if (target.equals(value.asText())) return true;
        return false;
    }

    private static Observation observe(State state, DurableTurn turn) {
        if (state.cursor() != null) {
            try {
                var page = turn.listEvents(state.cursor(), 128);
                var interactions = new TreeMap<>(state.interactions());
                for (var event : page.events()) {
                    if (event.type().startsWith("interaction."))
                        projectInteraction(interactions, event.data());
                }
                var view = turn.status();
                if (!view.status().terminal())
                    return new Observation(view, page.cursor(), interactions);
            } catch (DurableException error) {
                if (error.code() != DurableException.Code.CURSOR_EXPIRED) throw error;
            }
        }
        return snapshot(turn);
    }

    private static Observation snapshot(DurableTurn turn) {
        var snapshot = turn.snapshot();
        var interactions = new TreeMap<String, JsonNode>();
        snapshot.projection()
                .path("interactions")
                .forEach(interaction -> projectInteraction(interactions, interaction));
        return new Observation(snapshot.turns().get(0), snapshot.cursor(), interactions);
    }

    private static void projectInteraction(
            Map<String, JsonNode> interactions, JsonNode interaction) {
        if (!interaction.path("automatic").asBoolean())
            interactions.put(interaction.required("id").asText(), interaction);
    }

    private static List<RemoteControl> controls(Frame frame, State state, TurnStatus remoteStatus) {
        var controls = new ArrayList<RemoteControl>();
        var interactions = new TreeMap<String, String>();
        state.interactions()
                .keySet()
                .forEach(id -> interactions.put("interaction:" + interactionId(state, id), id));
        for (var signal : frame.signals()) {
            if ((signal.key().equals("input:steer") || signal.key().equals("input:inject"))
                    && remoteStatus != TurnStatus.QUEUED) {
                controls.add(new RemoteControl(signal, null));
            } else if (interactions.containsKey(signal.key())) {
                controls.add(new RemoteControl(signal, interactions.get(signal.key())));
            }
        }
        return controls;
    }

    private static List<EventInput> deliverControls(State state, DurableTurn turn) {
        var events = new ArrayList<EventInput>();
        for (var control : state.controls()) {
            var signal = control.signal();
            String request =
                    "control:" + DurableJson.hash(List.of(state.localTurnId(), signal.id()));
            var data = new TreeMap<String, String>();
            data.put("requestId", signal.id());
            data.put("remoteRequestId", request);
            try {
                switch (signal.key()) {
                    case "input:steer" ->
                            turn.steer(request, DurableJson.convert(signal.value(), Input.class));
                    case "input:inject" ->
                            turn.inject(request, DurableJson.convert(signal.value(), Input.class));
                    default -> turn.respond(request, control.interactionId(), signal.value());
                }
                data.put("status", "accepted");
            } catch (DurableException rejection) {
                if (rejection.code() != DurableException.Code.CONFLICT
                        && rejection.code() != DurableException.Code.NOT_FOUND
                        && rejection.code() != DurableException.Code.INVALID) throw rejection;
                // A missing/unreachable Turn is not evidence that the command was rejected.
                turn.status();
                data.put("status", "rejected");
                data.put("code", rejection.code().name());
            }
            events.add(
                    new EventInput(request, "x.remote-subagent.control", DurableJson.value(data)));
        }
        return events;
    }

    private static String interactionId(State state, String id) {
        return "remote_" + DurableJson.hash(List.of(state.localTurnId(), id));
    }

    private static ArrayList<EventInput> interactionChanges(
            State old, State next, Observation view) {
        var events = new ArrayList<EventInput>();
        next.interactions()
                .forEach(
                        (id, value) -> {
                            if (!old.interactions().containsKey(id))
                                events.add(interaction(next, id, value, "pending"));
                        });
        old.interactions()
                .forEach(
                        (id, value) -> {
                            if (!next.interactions().containsKey(id)) {
                                var current = view.interactions().get(id);
                                String status =
                                        current != null
                                                        && "resolved"
                                                                .equals(
                                                                        current.path("status")
                                                                                .asText())
                                                ? "resolved"
                                                : "cancelled";
                                events.add(interaction(old, id, value, status));
                            }
                        });
        return events;
    }

    private EventInput admissionEvent(State state) {
        return new EventInput(
                "remote-admitted:" + state.localTurnId(),
                "x.remote-subagent.admitted",
                DurableJson.value(
                        Map.of(
                                "endpointId",
                                endpointId,
                                "session",
                                state.session(),
                                "threadId",
                                state.remoteThreadId(),
                                "turnId",
                                state.remoteTurnId())));
    }

    private static EventInput outcomeEvent(State state, TurnView outcome) {
        return new EventInput(
                "remote-outcome:" + state.localTurnId(),
                "x.remote-subagent.outcome",
                DurableJson.value(Map.of("turnId", outcome.turnId(), "status", outcome.status())));
    }

    private static EventInput interaction(State state, String id, JsonNode source, String status) {
        String localId = interactionId(state, id);
        boolean requested = status.equals("pending");
        return new EventInput(
                localId + ":" + status,
                requested ? "interaction.requested" : "interaction.resolved",
                DurableJson.value(
                        Map.of(
                                "id",
                                localId,
                                "requestId",
                                localId,
                                "turnId",
                                state.localTurnId(),
                                "key",
                                "interaction:" + localId,
                                "kind",
                                source.required("kind"),
                                "status",
                                status,
                                "automatic",
                                false,
                                "call",
                                source.path("call").isMissingNode()
                                        ? DurableJson.value(null)
                                        : source.path("call"))));
    }

    private void waitForRemote(
            HarnessContext context, Frame frame, State old, State next, List<EventInput> events) {
        String key =
                next.interactions().keySet().stream()
                        .sorted()
                        .map(id -> "interaction:" + interactionId(next, id))
                        .filter(
                                candidate ->
                                        frame.signals().stream()
                                                .noneMatch(
                                                        signal -> candidate.equals(signal.key())))
                        .filter(
                                candidate ->
                                        old.controls().stream()
                                                .noneMatch(
                                                        control ->
                                                                candidate.equals(
                                                                        control.signal().key())))
                        .findFirst()
                        .orElse(POLL);
        addProgress(frame, old, next, events);
        var wait =
                new WaitCondition(
                        key,
                        Math.addExact(context.verifyControl().now(), pollMillis),
                        webhookRoutes == null
                                ? List.of()
                                : List.of(WaitCondition.REMOTE_SUBAGENT_EVENT));
        commit(context, frame, next, TurnStatus.WAITING, wait, List.of(), events, null, null);
    }

    private static void addProgress(Frame frame, State old, State next, List<EventInput> events) {
        if (next.progress() != null && !Objects.equals(old.progress(), next.progress()))
            events.add(
                    new EventInput(
                            "remote-progress:" + next.localTurnId() + ":" + frame.turn().revision(),
                            "x.remote-subagent.progress",
                            DurableJson.value(next.progress())));
    }

    private static boolean commit(
            HarnessContext context,
            Frame frame,
            State state,
            TurnStatus status,
            WaitCondition wait,
            List<String> consumed,
            List<EventInput> events,
            JsonNode output,
            String error) {
        var applied =
                Stream.concat(
                                consumed.stream(),
                                frame.signals().stream()
                                        .filter(
                                                signal ->
                                                        WaitCondition.REMOTE_SUBAGENT_EVENT.equals(
                                                                signal.key()))
                                        .map(Signal::id))
                        .toList();
        try {
            context.commit(
                    new Commit(
                            "remote:" + frame.turn().revision(),
                            frame.turn().revision(),
                            DurableJson.value(state),
                            List.of(),
                            List.of(),
                            applied,
                            events,
                            status,
                            wait,
                            output,
                            error));
            return true;
        } catch (DurableException race) {
            if (race.code() != DurableException.Code.CONFLICT
                    || context.frame().turn().revision() == frame.turn().revision()) throw race;
            return false;
        }
    }
}
