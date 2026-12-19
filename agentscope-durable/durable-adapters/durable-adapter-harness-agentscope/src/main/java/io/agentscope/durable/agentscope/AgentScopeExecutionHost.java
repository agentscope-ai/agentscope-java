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

package io.agentscope.durable.agentscope;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalSchedulers;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelRequestObserver;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.BackgroundCompletion;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.TurnInputs;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ModelExecutions;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.codec.agentscope.DurableEventSchemas;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Coordinates input/control, finalization and completed model replay within one fenced invocation. */
final class AgentScopeExecutionHost implements AgentExecutionHost, ModelInvocation {
    private record Frame(
            String id,
            long startedAt,
            String zone,
            Msg result,
            String stateJson,
            AgentExecutionPosition position,
            SessionResources.Version workspaceVersion) {}

    private final HarnessContext durable;
    private final BackendThreadJournal log;
    private final ModelExecutions modelExecutions;
    private final String modelRoute;
    private final ToolHookJournal toolHooks;
    private DurableWorkspaceStore workspace;
    private QueuedModelRequest pendingRequest;
    private boolean queuedFallback;

    private static final class RemoteModelFailure extends IllegalStateException {
        RemoteModelFailure(String message) {
            super(message);
        }
    }

    private int pendingIteration;
    private long replyDeadline;
    private final long replyTimeoutMillis;
    private ModelExecutions.View queuedResult;
    private WaitCondition waitingForModel;

    WaitCondition waitingForModel() {
        return waitingForModel;
    }

    private Frame frame;
    private long replayAfter;
    private final Map<String, String> pendingProviderKeys = new LinkedHashMap<>();
    private boolean replayingModelReply;
    private final Set<String> replayed = new HashSet<>();
    private boolean completed;
    private boolean yieldingForDrain;
    private boolean waitingForNativeReconciliation;
    private volatile boolean active;
    private RuntimeContext context;
    private Toolkit toolkit;
    private final AtomicInteger slot = new AtomicInteger();
    private final AtomicInteger storageSlot = new AtomicInteger();

    private boolean deferInvocationStart;
    private volatile InvocationRecorder startupRecorder;

    void deferInvocationStart(boolean defer) {
        this.deferInvocationStart = defer;
    }

    @Override
    public boolean defersInvocationStart() {
        return deferInvocationStart;
    }

    @Override
    public Mono<Void> startInvocation(
            InvocationRecorder recorder, List<Msg> input, AgentState state) {
        restrict(state);
        return recorder.start(input, state, deferInvocationStart, PreparationScheduler::onWorker)
                .doOnSuccess(ignored -> startupRecorder = recorder);
    }

    void beforeWorkspaceMutation() {
        var recorder = startupRecorder;
        if (recorder != null) recorder.flushStartupNow();
    }

    @Override
    public <T> Mono<T> blockingPreparation(String queueStage, Callable<T> action) {
        return schedulePreparation(queueStage, Mono.fromCallable(action), false);
    }

    @Override
    public <T> T measurePreparation(String stage, Supplier<T> action) {
        try (var timing = PreparationTiming.start(stage, durable.lease().turnId())) {
            return action.get();
        }
    }

    private <T> Mono<T> schedulePreparation(
            String stage, Mono<T> action, boolean allowCommitWorker) {
        return Mono.defer(
                () -> {
                    var timing = PreparationTiming.start(stage, durable.lease().turnId());
                    var timed =
                            Mono.defer(
                                    () -> {
                                        if (timing != null) timing.close();
                                        return action;
                                    });
                    if (PreparationScheduler.onWorker()
                            || (allowCommitWorker && JournalSchedulers.onCommitWorker()))
                        return timed;
                    return timed.subscribeOn(PreparationScheduler.INSTANCE);
                });
    }

    @Override
    public Mono<Void> beforeBoundary(Boundary boundary, RuntimeContext runtime, AgentState state) {
        Mono<Void> action =
                Mono.defer(
                        () -> {
                            checkControl();
                            if (boundary == Boundary.REASONING) {
                                context = runtime;
                                if (pendingRequest != null
                                        && InvocationRecorder.from(runtime)
                                                        .executionPosition()
                                                        .reasoningIteration()
                                                > pendingIteration) pendingRequest = null;
                                if (pendingRequest == null) {
                                    queuedFallback = false;
                                    return toolHooks
                                            .normalizeRecovered(runtime, state)
                                            .defaultIfEmpty(false)
                                            .doOnNext(
                                                    normalized -> {
                                                        var turnId = durable.lease().turnId();
                                                        TurnInputs ready;
                                                        try (var timing =
                                                                PreparationTiming.start(
                                                                        "reasoning.inputs",
                                                                        turnId)) {
                                                            ready = durable.pendingInputs();
                                                        }
                                                        checkControl(
                                                                ready.control().status(),
                                                                ready.control()
                                                                        .cancellationRequested());
                                                        if (!replayingModelReply)
                                                            AgentScopeToolResults
                                                                    .joinCompletedBatch(
                                                                            state.contextMutable());
                                                        replayingModelReply = false;
                                                        applyInputs(
                                                                runtime, state, ready.signals());
                                                    })
                                            .then();
                                }
                            }
                            return Mono.<Void>empty();
                        });
        if (boundary == Boundary.REASONING)
            return schedulePreparation("boundary.REASONING.queue", action, true);
        return Mono.defer(
                () -> {
                    var timing =
                            PreparationTiming.start(
                                    "boundary." + boundary.name() + ".queue",
                                    durable.lease().turnId());
                    var timed =
                            Mono.defer(
                                    () -> {
                                        if (timing != null) timing.close();
                                        return action;
                                    });
                    return boundary == Boundary.MODEL || JournalSchedulers.onCommitWorker()
                            ? timed
                            : timed.subscribeOn(Schedulers.boundedElastic());
                });
    }

    private void checkControl() {
        var control = durable.control();
        checkControl(control.status(), control.cancellationRequested());
    }

    boolean yieldingForDrain() {
        return yieldingForDrain;
    }

    boolean waitingForNativeReconciliation() {
        return waitingForNativeReconciliation;
    }

    private void checkControl(TurnView turn) {
        checkControl(turn.status(), turn.cancellationRequested());
    }

    private void checkControl(TurnStatus status, boolean cancellationRequested) {
        if (cancellationRequested)
            throw new DurableException(
                    DurableException.Code.FENCED, "Cancellation requests a durable handoff");
        if (status == TurnStatus.PAUSING) throw new AgentExecutionHost.Paused();
        if (durable.draining()) {
            yieldingForDrain = true;
            throw new AgentExecutionHost.Paused();
        }
    }

    private void applyInputs(RuntimeContext runtime, AgentState state, List<Signal> signals) {
        var pending =
                signals.stream()
                        .filter(
                                signal ->
                                        Set.of(
                                                        "input:steer",
                                                        "input:inject",
                                                        BackgroundCompletion.SIGNAL_KEY)
                                                .contains(signal.key()))
                        .toList();
        if (pending.isEmpty()) return;
        var recorder = InvocationRecorder.from(runtime);
        if (recorder == null)
            throw new IllegalStateException("Durable input requires a native recorder");
        var known = new HashSet<String>();
        state.getContext().forEach(message -> known.add(message.getId()));
        var ids = new ArrayList<String>();
        for (var signal : pending) {
            String messageId =
                    signal.messageId() == null ? "signal:" + signal.id() : signal.messageId();
            var message =
                    BackgroundCompletion.SIGNAL_KEY.equals(signal.key())
                            ? backgroundMessage(
                                    messageId,
                                    DurableJson.convert(signal.value(), BackgroundCompletion.class))
                            : AgentScopeMessages.input(signal.value(), messageId);
            if (known.add(message.getId())) state.contextMutable().add(message);
            ids.add(signal.id());
        }
        log.consuming(ids);
        try {
            recorder.checkpointedRecordNow(
                    state, "durable_input", "input/applied", Map.of("commandIds", ids));
        } catch (RuntimeException conflict) {
            var remaining = durable.pendingInputs().signals().stream().map(Signal::id).toList();
            if (!remaining.containsAll(ids)) {
                durable.stop();
                throw new DurableException(
                        DurableException.Code.FENCED, "Input changed before application", conflict);
            }
            throw conflict;
        }
    }

    private static Msg backgroundMessage(String id, BackgroundCompletion completion) {
        return UserMessage.builder()
                .id(id)
                .textContent(
                        "Automated background result for job %s (child Thread %s, Turn %s): %s."
                                        .formatted(
                                                completion.jobId(),
                                                completion.child().thread().threadId(),
                                                completion.child().turnId(),
                                                completion.status())
                                + (completion.summary().isEmpty()
                                        ? ""
                                        : "\n" + completion.summary())
                                + "\nUse get_job for the full result.")
                .metadata(Map.of(Msg.METADATA_SYNTHETIC, true, "backgroundCompletion", completion))
                .build();
    }

    void workspace(DurableWorkspaceStore workspace) {
        this.workspace = workspace;
    }

    void toolkit(Toolkit toolkit) {
        this.toolkit = toolkit;
    }

    private void restrict(AgentState state) {
        var policy = durable.initialFrame().delegationPolicy();
        if (policy != null && policy.readOnly()) state.getPlanModeContext().setPlanActive(true);
    }

    private boolean deniedByDelegation(DelegationPolicy policy, ToolUseBlock call) {
        var tool = toolkit == null ? null : toolkit.getTool(call.getName());
        if (policy.readOnly() && (tool == null || !tool.isReadOnly())) return true;
        for (var rule : policy.denyRules()) {
            if (!rule.toolName().equals(call.getName())) continue;
            if (rule.pattern() == null
                    || rule.pattern().isEmpty()
                    || !(tool instanceof ToolBase base)
                    || toolkit.isExternalTool(call.getName())
                    || base.matchRule(rule.pattern(), call.getInput())) return true;
        }
        return false;
    }

    String resourceTimestamp() {
        return active ? Instant.ofEpochMilli(frame.startedAt()).toString() : null;
    }

    String resourceIdentity() {
        return active
                ? "finalization:" + frame.id() + ":io:" + storageSlot.getAndIncrement()
                : UUID.randomUUID().toString();
    }

    @Override
    public Mono<ToolPlan> prepareTools(
            RuntimeContext runtime, AgentState state, List<ToolUseBlock> calls) {
        restrict(state);
        return toolHooks
                .prepare(runtime, state, calls)
                .map(
                        plan -> {
                            var policy = durable.initialFrame().delegationPolicy();
                            var denied = new HashSet<>(plan.denied());
                            for (var call : plan.calls()) {
                                if (policy != null && deniedByDelegation(policy, call))
                                    denied.add(call.getId());
                                if (!denied.contains(call.getId()))
                                    log.captureDelegationContext(call, state);
                            }
                            return new ToolPlan(plan.calls(), plan.confirm(), denied);
                        });
    }

    @Override
    public Mono<ToolResultBlock> normalizeToolResult(
            RuntimeContext runtime, ToolUseBlock call, ToolResultBlock result) {
        var lease = durable.lease();
        if (log.unsettledNativeTool(lease.turnId(), call.getId())) {
            waitingForNativeReconciliation = true;
            return Mono.error(new AgentExecutionHost.Paused());
        }
        String executionId =
                TransactionalSessionBackend.executionId(
                        lease.thread(), lease.turnId(), call.getId());
        return toolHooks.normalize(
                executionId,
                call,
                result,
                fact ->
                        InvocationRecorder.from(runtime)
                                .recordNow(DurableEventSchemas.TOOL_NORMALIZED, fact));
    }

    AgentScopeExecutionHost(
            HarnessContext durable,
            BackendThreadJournal log,
            ModelExecutions modelExecutions,
            String modelRoute,
            Duration replyTimeout,
            ToolHookJournal toolHooks) {
        this.durable = durable;
        this.log = log;
        this.modelExecutions = modelExecutions;
        this.modelRoute = modelRoute;
        this.toolHooks = toolHooks;
        this.replyTimeoutMillis = replyTimeout.toMillis();
        String currentTurnId = durable.lease().turnId();
        for (var event : log.scan(log.recoveryPosition(), log.head().seq())) {
            var type = event.type();
            if ("state/checkpoint".equals(type)) {
                replayAfter = event.seq();
                pendingProviderKeys.clear();
                replayingModelReply = false;
            }
            if (!currentTurnId.equals(event.turnId())) continue;
            if ("state/checkpoint".equals(type)) {
                if (pendingRequest != null) {
                    var data = event.data();
                    if (data.get("executionPosition") instanceof Map<?, ?> position
                            && position.get("reasoningIteration") instanceof Number iteration
                            && iteration.intValue() > pendingIteration) pendingRequest = null;
                }
                continue;
            }
            if ("request/prepared".equals(type)) {
                var data = event.data();
                if (data.get("durableRequestHash") instanceof String hash
                        && data.get("durableProviderKey") instanceof String key)
                    pendingProviderKeys.put(hash, key);
            } else if ("model/end".equals(type)) {
                var data = event.data();
                if (data.get(ModelCapture.OUTCOME) instanceof Map<?, ?> outcome)
                    pendingProviderKeys.remove(outcome.get("replayHash"));
                // A recorded local reply replays against its original request.
                if ("completed".equals(data.get("status"))
                        && data.containsKey(ModelCapture.OUTCOME)) replayingModelReply = true;
            } else if (DurableEventSchemas.QUEUED_MODEL.equals(type)) {
                var data = event.data();
                pendingRequest =
                        DurableJson.convert(
                                DurableJson.value(data.get("request")), QueuedModelRequest.class);
                pendingIteration = ((Number) data.get("iteration")).intValue();
                queuedFallback = Boolean.TRUE.equals(data.get("fallback"));
                replyDeadline = 0;
            } else if (DurableEventSchemas.MODEL_ACCEPTED.equals(type)) {
                var data = event.data();
                if (isQueued(data.get("modelCallId")))
                    replyDeadline = ((Number) data.get("replyDeadline")).longValue();
            }
            if (DurableEventSchemas.START.equals(type)) {
                var data = event.data();
                frame =
                        new Frame(
                                (String) data.get("id"),
                                ((Number) data.get("startedAt")).longValue(),
                                (String) data.get("zone"),
                                JsonUtils.getJsonCodec()
                                        .convertValue(data.get("result"), Msg.class),
                                (String) data.get("stateJson"),
                                JsonUtils.getJsonCodec()
                                        .convertValue(
                                                data.get("executionPosition"),
                                                AgentExecutionPosition.class),
                                DurableJson.convert(
                                        DurableJson.value(data.get("workspaceVersion")),
                                        SessionResources.Version.class));
                completed = false;
            } else if (DurableEventSchemas.END.equals(type) && frame != null) {
                var data = event.data();
                if (frame.id().equals(data.get("id"))) completed = true;
            }
            if ("run/end".equals(type) && completed) {
                // A later invocation for accepted input must not replay this finished reply.
                frame = null;
                completed = false;
            }
        }
    }

    boolean pending() {
        return frame != null && !completed;
    }

    void restoreEntry() {
        if (pending())
            log.append(
                    durable.lease().turnId(),
                    List.of(
                            Map.entry(
                                    "state/checkpoint",
                                    Map.of(
                                            "stateJson",
                                            frame.stateJson(),
                                            "reason",
                                            "durable_finalization_replay",
                                            "executionPosition",
                                            frame.position()))));
    }

    public Msg resumeResult() {
        return frame == null ? null : frame.result();
    }

    public Mono<Void> finish(
            RuntimeContext runtime, Msg result, Supplier<Mono<Void>> continuation) {
        if (RunOutcome.fromResult(result).status() != RunOutcome.Status.COMPLETED)
            return continuation.get();
        return Mono.<Void>defer(
                        () -> {
                            if (completed) return Mono.empty();
                            // Preserve an already generated reply before the continuation checks
                            // pause. Replaying this frame must not invoke the primary model again.
                            if (durable.control().cancellationRequested())
                                throw new DurableException(
                                        DurableException.Code.FENCED,
                                        "Cancellation requests a durable handoff");
                            context = runtime;
                            var recorder = InvocationRecorder.from(runtime);
                            recorder.finalizationStep();
                            var workspaceVersion =
                                    workspace.beginFinalization(
                                            frame == null ? null : frame.workspaceVersion());
                            if (frame == null) {
                                frame =
                                        new Frame(
                                                UUID.randomUUID().toString(),
                                                System.currentTimeMillis(),
                                                ZoneId.systemDefault().getId(),
                                                result,
                                                runtime.getAgentState().toJson(),
                                                recorder.executionPosition(),
                                                workspaceVersion);
                                recorder.append(
                                        DurableEventSchemas.START,
                                        Map.of(
                                                "id",
                                                frame.id(),
                                                "startedAt",
                                                frame.startedAt(),
                                                "zone",
                                                frame.zone(),
                                                "result",
                                                result,
                                                "stateJson",
                                                frame.stateJson(),
                                                "executionPosition",
                                                frame.position(),
                                                "workspaceVersion",
                                                frame.workspaceVersion()),
                                        true);
                                recorder.checkpointNow(
                                        runtime.getAgentState(), "durable_finalization_start");
                            }
                            Clock previous = runtime.get(Clock.class);
                            runtime.put(
                                    Clock.class,
                                    Clock.fixed(
                                            Instant.ofEpochMilli(frame.startedAt()),
                                            ZoneId.of(frame.zone())));
                            slot.set(0);
                            storageSlot.set(0);
                            active = true;
                            return Mono.defer(continuation)
                                    .then(
                                            Mono.<Void>fromRunnable(
                                                    () -> {
                                                        durable.control();
                                                        recorder.append(
                                                                DurableEventSchemas.END,
                                                                Map.of("id", frame.id()),
                                                                true);
                                                        recorder.captureState(
                                                                runtime.getAgentState(),
                                                                "durable_finalization_completed");
                                                        completed = true;
                                                    }))
                                    .doFinally(
                                            signal -> {
                                                active = false;
                                                workspace.endFinalization();
                                                runtime.put(Clock.class, previous);
                                            });
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Flux<ChatResponse> stream(
            String model,
            String purpose,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options,
            Function<String, Flux<ChatResponse>> next) {
        return Flux.defer(
                () -> {
                    var timing = PreparationTiming.start("model.queue", durable.lease().turnId());
                    if (timing != null) timing.close();
                    // The start facts and the authoritative stop check commit together.
                    // Recovery of an already completed model needs only cached control.
                    checkControl();
                    var digest = requestDigest(model, purpose, messages, tools, options);
                    String hash = digest.current();
                    String id = null;
                    var history = log.scan(log.recoveryPosition(), log.head().seq());
                    boolean finalization = active;
                    int index = finalization ? slot.getAndIncrement() : -1;
                    long checkpoint = finalization ? 0 : replayAfter;
                    String turnId = durable.lease().turnId();
                    if (finalization) {
                        var modelEnds = new ArrayList<JournalEvent>();
                        for (var event : history) {
                            var type = event.type();
                            if (DurableEventSchemas.MODEL.equals(type)) {
                                var data = event.data();
                                if (frame.id().equals(data.get("frame"))
                                        && ((Number) data.get("slot")).intValue() == index) {
                                    if (!digest.matches(data.get("requestHash")))
                                        throw new DurableException(
                                                DurableException.Code.CONFLICT,
                                                "Finalization replay request differs");
                                    id = (String) data.get("modelCallId");
                                }
                            } else if (turnId.equals(event.turnId()) && "model/end".equals(type)) {
                                modelEnds.add(event);
                            }
                        }
                        if (id == null) {
                            id = UUID.randomUUID().toString();
                            var recorder = InvocationRecorder.from(context);
                            recorder.append(
                                    DurableEventSchemas.MODEL,
                                    Map.of(
                                            "frame",
                                            frame.id(),
                                            "slot",
                                            index,
                                            "requestHash",
                                            hash,
                                            "modelCallId",
                                            id),
                                    true);
                        }
                        for (var event : modelEnds) {
                            var data = event.data();
                            if (!"completed".equals(data.get("status"))) continue;
                            if (!(data.get(ModelCapture.OUTCOME) instanceof Map<?, ?> outcome))
                                continue;
                            if (!replayed.contains(event.eventId())
                                    && digest.matches(outcome.get("replayHash"))
                                    && id.equals(data.get("modelCallId"))) {
                                replayed.add(event.eventId());
                                log.replayModel(String.valueOf(data.get("modelCallId")));
                                return Flux.fromIterable((List<?>) outcome.get("responses"))
                                        .map(value -> response((Map<?, ?>) value));
                            }
                        }
                    } else {
                        for (var event : history) {
                            if (!turnId.equals(event.turnId()) || !"model/end".equals(event.type()))
                                continue;
                            var data = event.data();
                            if (!"completed".equals(data.get("status"))) continue;
                            if (!(data.get(ModelCapture.OUTCOME) instanceof Map<?, ?> outcome))
                                continue;
                            boolean pendingReasoning =
                                    "REASONING".equals(purpose)
                                            && isQueued(data.get("modelCallId"))
                                            && model.equals(pendingRequest.model())
                                            && InvocationRecorder.from(context)
                                                            .executionPosition()
                                                            .reasoningIteration()
                                                    == pendingIteration;
                            if (!replayed.contains(event.eventId())
                                    && (pendingReasoning
                                            || digest.matches(outcome.get("replayHash"))
                                                    && event.seq() > checkpoint)) {
                                replayed.add(event.eventId());
                                log.replayModel(String.valueOf(data.get("modelCallId")));
                                return Flux.fromIterable((List<?>) outcome.get("responses"))
                                        .map(value -> response((Map<?, ?>) value));
                            }
                        }
                    }
                    String candidate = id == null ? UUID.randomUUID().toString() : id;
                    String call =
                            "REASONING".equals(purpose)
                                            && (modelExecutions != null || pendingRequest != null)
                                    ? prepareQueued(candidate, model, messages, tools, options)
                                    : candidate;
                    Flux<ChatResponse> invoke =
                            Flux.defer(
                                            () -> {
                                                String key = pendingProviderKeys.remove(hash);
                                                if (key == null && !pendingProviderKeys.isEmpty())
                                                    key =
                                                            pendingProviderKeys.remove(
                                                                    digest.legacy().get());
                                                log.modelStarted(
                                                        call,
                                                        new ModelCapture(
                                                                model,
                                                                purpose,
                                                                messages,
                                                                tools,
                                                                options,
                                                                hash,
                                                                key == null ? call : key));
                                                return next.apply(call);
                                            })
                                    .doOnNext(chunk -> log.modelChunk(call, chunk));
                    return isQueued(call) && replyDeadline > 0
                            ? checkQueuedReplyAsync().thenMany(invoke)
                            : invoke;
                });
    }

    @Override
    public GenerateOptions providerOptions(String callId, GenerateOptions options) {
        options = ModelExecutor.providerOptions(durable.settings(), options);
        if (options != null
                && options.getAdditionalHeaders().keySet().stream()
                        .anyMatch("Idempotency-Key"::equalsIgnoreCase)) return options;
        return GenerateOptions.mergeOptions(
                options,
                GenerateOptions.builder()
                        .additionalHeader("Idempotency-Key", log.providerKey(callId))
                        .build());
    }

    private Mono<Void> checkQueuedReplyAsync() {
        return Mono.defer(
                () -> {
                    var timing =
                            PreparationTiming.start(
                                    "model.recovery.queue", durable.lease().turnId());
                    return Mono.<Void>fromRunnable(
                                    () -> {
                                        if (timing != null) timing.close();
                                        checkControl();
                                        checkQueuedReply();
                                    })
                            .subscribeOn(Schedulers.boundedElastic());
                });
    }

    private String prepareQueued(
            String id,
            String model,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options) {
        var recorder = InvocationRecorder.from(context);
        int iteration = recorder.executionPosition().reasoningIteration();
        if (pendingRequest == null) {
            pendingRequest =
                    QueuedModelRequest.prepare(
                                    durable.lease().thread(),
                                    durable.lease().turnId(),
                                    id,
                                    model,
                                    messages,
                                    tools,
                                    options)
                            .withPreview(
                                    new QueuedModelRequest.PreviewTarget(
                                            AgentScopeMessageEvents.reasoningMessageId(
                                                    durable.lease().turnId(), iteration),
                                            context.getRunId(),
                                            recorder.stepId(),
                                            1,
                                            log.previewsThinking()));
            recorder.append(
                    DurableEventSchemas.QUEUED_MODEL,
                    Map.of(
                            "request",
                            pendingRequest,
                            "iteration",
                            iteration,
                            "fallback",
                            queuedFallback),
                    true);
            pendingIteration = iteration;
            replyDeadline = 0;
        }
        if (iteration != pendingIteration || !model.equals(pendingRequest.model()))
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Recovered reasoning position changed for call " + pendingRequest.callId());
        return pendingRequest.callId();
    }

    private void checkQueuedReply() {
        var key = pendingRequest.executionKey();
        var view = modelExecutions.query(key);
        if (view == null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Admitted model execution is missing");
        if (!view.available()) {
            checkReplyDeadline(durable.now());
            waitingForModel = new WaitCondition(key.wakeKey(), replyDeadline);
            throw new AgentExecutionHost.Paused();
        }
        queuedResult = view;
    }

    private boolean isQueued(Object callId) {
        return pendingRequest != null && pendingRequest.callId().equals(callId);
    }

    @Override
    public boolean resumingFallback(String purpose) {
        return "REASONING".equals(purpose) && pendingRequest != null && queuedFallback;
    }

    @Override
    public boolean beginFallback(String purpose, Throwable cause) {
        if (!"REASONING".equals(purpose) || modelExecutions == null && pendingRequest == null)
            return true;
        if (pendingRequest != null && !(cause instanceof RemoteModelFailure)) return false;
        pendingRequest = null;
        queuedFallback = true;
        return true;
    }

    @Override
    public Route route(Call call) {
        String callId = call.callId();
        if (!isQueued(callId)) return new Direct();
        if (replyDeadline > 0) return new Resume(Flux.defer(this::storedResponses));
        return new Suspend(
                Mono.<Void>fromRunnable(
                                () -> {
                                    if (modelExecutions == null)
                                        throw new DurableException(
                                                DurableException.Code.INCOMPATIBLE,
                                                "Model execution ledger is missing");
                                    try {
                                        modelExecutions.submit(
                                                new ModelExecutions.Request(
                                                        pendingRequest.executionKey(),
                                                        modelRoute,
                                                        DurableJson.value(pendingRequest)));
                                    } catch (DurableException error) {
                                        throw error;
                                    } catch (RuntimeException error) {
                                        throw new DurableException(
                                                DurableException.Code.UNAVAILABLE,
                                                "Model admission outcome unknown for call "
                                                        + callId,
                                                error);
                                    }
                                    replyDeadline =
                                            Math.addExact(durable.now(), replyTimeoutMillis);
                                    var recorder = InvocationRecorder.from(context);
                                    recorder.append(
                                            DurableEventSchemas.MODEL_ACCEPTED,
                                            Map.of(
                                                    "modelCallId",
                                                    callId,
                                                    "replyDeadline",
                                                    replyDeadline),
                                            true);
                                    recorder.flushNow();
                                    waitingForModel =
                                            new WaitCondition(
                                                    pendingRequest.executionKey().wakeKey(),
                                                    replyDeadline);
                                })
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    private Flux<ChatResponse> storedResponses() {
        var view = queuedResult;
        var outcome = view.outcome();
        String callId = pendingRequest.callId();
        Flux<ChatResponse> reply;
        if (outcome.status() == ModelExecutions.Status.SUCCEEDED) {
            log.suppressCompletedModelPreviews(InvocationRecorder.from(context).stepId());
            reply =
                    Flux.fromIterable(List.of(view.response()))
                            .map(chunk -> response(DurableJson.convert(chunk, Map.class)));
        } else if (outcome.retryable()) reply = Flux.error(retryQueued(callId));
        else if (outcome.status() == ModelExecutions.Status.FAILED)
            reply =
                    Flux.error(
                            new RemoteModelFailure(
                                    "Remote model call " + callId + " failed: " + outcome.error()));
        else
            reply =
                    Flux.error(
                            new DurableException(
                                    DurableException.Code.INVALID,
                                    "Model execution "
                                            + outcome.status()
                                            + " for call "
                                            + callId
                                            + ": "
                                            + outcome.error()));
        return Flux.deferContextual(
                reactorContext -> {
                    ModelRequestObserver observer =
                            reactorContext.getOrDefault(ModelRequestObserver.class, null);
                    return observer == null
                            ? reply
                            : observer.observe(reply, pendingRequest.model(), "queued");
                });
    }

    private DurableException retryQueued(String callId) {
        var old = pendingRequest;
        pendingRequest =
                new QueuedModelRequest(
                        old.thread(),
                        old.turnId(),
                        UUID.randomUUID().toString(),
                        old.model(),
                        old.messages(),
                        old.tools(),
                        old.options(),
                        new QueuedModelRequest.PreviewTarget(
                                old.preview().messageId(),
                                context.getRunId(),
                                InvocationRecorder.from(context).stepId(),
                                old.preview().attempt() + 1,
                                old.preview().thinking()));
        InvocationRecorder.from(context)
                .checkpointedRecordNow(
                        context.getAgentState(),
                        "queued_model_retry",
                        DurableEventSchemas.QUEUED_MODEL,
                        Map.of(
                                "request",
                                pendingRequest,
                                "iteration",
                                pendingIteration,
                                "fallback",
                                queuedFallback));
        return new DurableException(
                DurableException.Code.UNAVAILABLE, "Retryable provider failure for call " + callId);
    }

    private void checkReplyDeadline(long now) {
        if (now >= replyDeadline)
            throw new DurableException(
                    DurableException.Code.INVALID,
                    "Model reply deadline exceeded for call " + pendingRequest.callId());
    }

    // Older journals hashed the full GenerateOptions. Only compute that digest on a miss,
    // and never serialize a host's retry policy to do so.
    record RequestDigest(String current, Supplier<String> legacy) {
        boolean matches(Object stored) {
            return current.equals(stored)
                    || (stored instanceof String && stored.equals(legacy.get()));
        }
    }

    static RequestDigest requestDigest(
            String model,
            String purpose,
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions options) {
        var normalized = new ArrayList<Object>();
        for (var message : messages) {
            var node = (ObjectNode) DurableJson.parse(JsonUtils.getJsonCodec().toJson(message));
            normalize(node);
            normalized.add(node);
        }
        var data = new LinkedHashMap<String, Object>();
        data.put("model", model);
        data.put("purpose", purpose);
        data.put("messages", normalized);
        data.put("tools", tools);
        data.put("options", QueuedModelRequest.generationOptions(options));
        return new RequestDigest(
                DurableJson.hash(data),
                () -> {
                    var legacy = new LinkedHashMap<>(data);
                    if (options != null) {
                        var fields = (ObjectNode) QueuedModelRequest.generationOptions(options);
                        fields.putNull("executionConfig");
                        fields.put("apiKey", options.getApiKey());
                        fields.put("baseUrl", options.getBaseUrl());
                        fields.put("endpointPath", options.getEndpointPath());
                        fields.set(
                                "additionalHeaders",
                                DurableJson.value(options.getAdditionalHeaders()));
                        fields.set(
                                "additionalQueryParams",
                                DurableJson.value(options.getAdditionalQueryParams()));
                        fields.set("toolChoice", DurableJson.value(options.getToolChoice()));
                        legacy.put("options", fields);
                    }
                    return DurableJson.hash(legacy);
                });
    }

    private static void normalize(ObjectNode message) {
        message.remove(List.of("id", "timestamp"));
        var originals = message.path("metadata").path("agentscope.context.original_system_inputs");
        if (originals.isArray())
            for (var original : originals) if (original instanceof ObjectNode node) normalize(node);
    }

    private static ChatResponse response(Map<?, ?> data) {
        var content = new ArrayList<ContentBlock>();
        if (data.get("content") instanceof List<?> blocks)
            for (var block : blocks)
                content.add(JsonUtils.getJsonCodec().convertValue(block, ContentBlock.class));
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) data.get("metadata");
        return ChatResponse.builder()
                .id((String) data.get("id"))
                .content(content)
                .usage(
                        data.get("usage") == null
                                ? null
                                : JsonUtils.getJsonCodec()
                                        .convertValue(data.get("usage"), ChatUsage.class))
                .metadata(metadata)
                .finishReason((String) data.get("finishReason"))
                .build();
    }
}
