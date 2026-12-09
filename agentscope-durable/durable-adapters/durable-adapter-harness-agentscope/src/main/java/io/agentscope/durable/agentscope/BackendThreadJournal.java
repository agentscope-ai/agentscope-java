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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalEventTypes;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.TaskVerification;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DelegatedJobExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableMessages.Message;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.DelegationDeny;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.JournalAppend;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import io.agentscope.durable.DurableTypes.RunChange;
import io.agentscope.durable.DurableTypes.RunStatus;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.StepChange;
import io.agentscope.durable.DurableTypes.StepPhase;
import io.agentscope.durable.DurableTypes.StepStatus;
import io.agentscope.durable.DurableTypes.TokenUsage;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.VerificationView;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.DurableEventSchemas;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Native journal and durable effects share one fenced backend transaction. No second scheduler. */
final class BackendThreadJournal implements ThreadJournal {
    private final HarnessContext context;
    private final Map<String, String> executors;
    private final Map<String, DurableTool> durableTools;
    private final Map<String, ToolBinding> bindings;
    private final Map<String, JsonNode> delegationContexts = new LinkedHashMap<>();
    private final String initialInputId;
    private final JsonNode initialInput;
    private final Set<String> sealed = new HashSet<>();
    private final List<String> signalsToApply = new ArrayList<>();

    /**
     * Local export watermark per sink. The Durable journal is the source of truth and a fresh
     * journal instance replays the committed prefix, so the watermark stays in memory: a lost ACK
     * repeats events and every sink de-duplicates by event id.
     */
    private final Map<String, Long> exportCursors = new HashMap<>();

    @Override
    public void registerExportSink(io.agentscope.core.journal.JournalExportSink sink) {
        io.agentscope.core.journal.JournalExportRegistry.register(
                context.lease().thread().storageKey(), sink);
    }

    private void drainExports() {
        for (var sink :
                io.agentscope.core.journal.JournalExportRegistry.sinks(
                        context.lease().thread().storageKey())) {
            try {
                var exporter = new io.agentscope.core.journal.JournalExporter(this, sink);
                exporter.drain();
                // accept() only buffers; the sink writes on flush.
                exporter.flush();
            } catch (RuntimeException failure) {
                System.getLogger(BackendThreadJournal.class.getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Journal export failed for sink " + sink.name(),
                                failure);
            }
        }
    }

    private final Set<String> unappliedToolCalls = new HashSet<>();
    private volatile String owner;
    private final Object presentation = new Object();
    private final AgentScopeMessageEvents previews;
    private final boolean thinkingPreviews;
    private final AgentScopeToolEvents toolPreviews = new AgentScopeToolEvents();
    private long previewSequence;
    private final boolean saveThinking;
    private volatile String completedRemoteStep;

    @Override
    public Object journalOptions(GenerateOptions options) {
        return QueuedModelRequest.generationOptions(options);
    }

    boolean previewsThinking() {
        return thinkingPreviews;
    }

    boolean savesThinking() {
        return saveThinking;
    }

    void suppressCompletedModelPreviews(String step) {
        completedRemoteStep = step;
    }

    private final Map<String, NativeToolRecovery.Replay> replay;
    private final Map<String, ModelCapture> captures = new LinkedHashMap<>();
    private final Map<String, QueuedResultMetadata> queuedResultMetadata = new LinkedHashMap<>();

    private record QueuedResultMetadata(String runId, Map<String, Object> values) {}

    private ObjectNode cached;
    private final long recoveryPosition;
    private SessionResources.Version workspaceVersion;
    private AgentScopeMessageEvents messages;
    private AgentScopeToolEvents toolEvents = new AgentScopeToolEvents();

    BackendThreadJournal(HarnessContext context, Map<String, String> executors) {
        this(context, executors, Map.of(), AgentScopeAdapter.ThinkingPolicy.DISABLED);
    }

    BackendThreadJournal(
            HarnessContext context,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            AgentScopeAdapter.ThinkingPolicy thinking) {
        this(context, executors, bindings, thinking, Map.of(), Map.of());
    }

    BackendThreadJournal(
            HarnessContext context,
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            AgentScopeAdapter.ThinkingPolicy thinking,
            Map<String, NativeToolRecovery.Replay> replay,
            Map<String, DurableTool> durableTools) {
        this.durableTools = durableTools;
        this.replay = replay;
        thinkingPreviews = thinking.preview();
        saveThinking = thinking.save();
        previews = new AgentScopeMessageEvents(thinking.save());
        messages = new AgentScopeMessageEvents(thinking.save());
        this.bindings = bindings;
        DurableEventSchemas.ensureRegistered();
        this.context = context;
        this.executors = executors;
        var frame = context.initialFrame();
        for (var tool : frame.tools())
            if (!tool.applied() && tool.request().call().parentCallId() == null)
                unappliedToolCalls.add(tool.request().call().callId());
        initialInputId = frame.turn().inputMessageId();
        initialInput = frame.input();
        var checkpoint = frame.checkpoint();
        if (!checkpoint.isNull()
                && !AgentScopeCheckpointCodec.STATE_VERSION.equals(
                        checkpoint.path("format").asText()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Unknown native checkpoint format");
        if (frame.turn().turnId().equals(checkpoint.path("workspaceTurn").asText()))
            workspaceVersion =
                    DurableJson.convert(
                            checkpoint.required("workspaceVersion"),
                            SessionResources.Version.class);
        cached =
                (ObjectNode)
                        DurableJson.value(
                                Map.of("format", AgentScopeCheckpointCodec.STATE_VERSION));
        cached.putArray("events");
        cached.putObject("receipts");
        var persistedHead = frame.journalHead();
        var commitId = persistedHead.commitId();
        cached.put(
                "lastCommit",
                commitId != null && commitId.startsWith("native:")
                        ? commitId.substring("native:".length())
                        : checkpoint.path("lastCommit").asText(null));
        recoveryPosition = persistedHead.replayAfter();
        long position = recoveryPosition;
        while (position < persistedHead.position()) {
            var page =
                    context.replayJournal(
                            position, (int) Math.min(1000, persistedHead.position() - position));
            for (var entry : page) {
                var event = DurableJson.convert(entry, JournalEvent.class);
                JournalEventTypes.validate(event);
                if (event.seq() != ++position)
                    throw new DurableException(
                            DurableException.Code.CONFLICT, "Native journal is discontinuous");
                cached.withArray("events").add(entry);
                messages.accept(event);
                previews.accept(event);
                toolPreviews.accept(event, previews);
                toolEvents.accept(event, messages);
            }
            if (page.isEmpty())
                throw new DurableException(
                        DurableException.Code.CONFLICT, "Native journal is truncated");
        }
        if (checkpoint.path("position").asLong() > position)
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Native checkpoint and journal disagree");
    }

    synchronized SessionResources.Version workspaceVersion() {
        return workspaceVersion;
    }

    synchronized void captureDelegationContext(ToolUseBlock call, AgentState state) {
        var binding = bindings.get(call.getName());
        if (!DelegatedJobExecutor.START.equals(call.getName()) || binding == null) return;
        Object name = call.getInput().get("agent");
        if (!(name instanceof String child)) return;
        var registered = binding.target().path("children").path(child);
        if (registered.isMissingNode()) return;
        var inherited = context.initialFrame().delegationPolicy();
        var deny = new LinkedHashSet<DelegationDeny>();
        if (inherited != null) deny.addAll(inherited.denyRules());
        if (registered.path("inheritPermissions").asBoolean())
            state.getPermissionContext()
                    .getDenyRules()
                    .values()
                    .forEach(
                            rules ->
                                    rules.forEach(
                                            rule ->
                                                    deny.add(
                                                            new DelegationDeny(
                                                                    rule.toolName(),
                                                                    rule.ruleContent()))));
        boolean readOnly =
                state.getPlanModeContext().isPlanActive()
                        || inherited != null && inherited.readOnly();
        var policy =
                readOnly || !deny.isEmpty()
                        ? new DelegationPolicy(readOnly, List.copyOf(deny))
                        : null;
        var history =
                registered.path("includeParentContext").asBoolean()
                        ? excerpt(state)
                        : List.<String>of();
        if (policy != null || !history.isEmpty())
            delegationContexts.put(
                    call.getId(),
                    DurableJson.value(new DurableSubagentTools.Context(history, policy)));
    }

    private static List<String> excerpt(AgentState state) {
        var messages = state.getContext();
        var text = new ArrayDeque<String>();
        for (int i = messages.size() - 1; i >= 0 && text.size() < 12; i--) {
            var message = messages.get(i);
            if (message.getRole() != MsgRole.USER && message.getRole() != MsgRole.ASSISTANT)
                continue;
            String value = message.getTextContent();
            if (value.isBlank()) continue;
            int end =
                    value.offsetByCodePoints(
                            0, Math.min(1000, value.codePointCount(0, value.length())));
            text.addFirst(
                    message.getRole().name().toLowerCase(Locale.ROOT)
                            + ": "
                            + value.substring(0, end));
        }
        return List.copyOf(text);
    }

    synchronized void pinWorkspace(SessionResources.Version version) {
        if (workspaceVersion != null && !workspaceVersion.equals(version))
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Workspace snapshot changed");
        workspaceVersion = version;
    }

    void replayModel(String callId) {
        synchronized (presentation) {
            previews.replayModel(callId);
        }
    }

    synchronized void modelStarted(String id, ModelCapture capture) {
        captures.put(id, capture);
    }

    synchronized String providerKey(String id) {
        return captures.get(id).providerKey;
    }

    synchronized void modelChunk(String id, ChatResponse chunk) {
        captures.get(id).accept(chunk);
    }

    private JournalEvent capture(JournalEvent event) {
        if (!durableTools.isEmpty() && "interaction/requested".equals(event.type())) {
            var call =
                    JsonUtils.getJsonCodec()
                            .convertValue(event.data().get("call"), ToolUseBlock.class);
            var tool = durableTools.get(call.getName());
            if (tool != null) {
                var data = new LinkedHashMap<>(event.data());
                data.put("phaseBinding", tool.binding());
                return new JournalEvent(
                        event.schemaVersion(),
                        event.eventId(),
                        event.seq(),
                        event.occurredAt(),
                        event.type(),
                        event.executionRunId(),
                        event.turnId(),
                        event.required(),
                        JsonUtils.getJsonCodec().toJson(data));
            }
        }
        if ("tool/dispatch".equals(event.type())
                && event.data().get("name") instanceof String name
                && !executors.containsKey(name)) {
            var data = new LinkedHashMap<>(event.data());
            data.put(
                    "replay",
                    replay.getOrDefault(name, NativeToolRecovery.Replay.NEVER)
                            .name()
                            .toLowerCase(Locale.ROOT));
            return new JournalEvent(
                    event.schemaVersion(),
                    event.eventId(),
                    event.seq(),
                    event.occurredAt(),
                    event.type(),
                    event.executionRunId(),
                    event.turnId(),
                    event.required(),
                    JsonUtils.getJsonCodec().toJson(data));
        }
        if ("model/request_started".equals(event.type())) {
            var capture = captures.get(String.valueOf(event.data().get("modelCallId")));
            if (capture != null) capture.nextAttempt();
        }
        boolean prepared = "request/prepared".equals(event.type());
        if (!prepared && !"model/end".equals(event.type())) return event;
        var capture = captures.get(String.valueOf(event.data().get("modelCallId")));
        if (capture == null) return event;
        var data = new LinkedHashMap<String, Object>(event.data());
        if (prepared) {
            data.put("durableRequestHash", capture.replayHash);
            data.put("durableProviderKey", capture.providerKey);
        } else data.put(ModelCapture.OUTCOME, capture.freeze(String.valueOf(data.get("status"))));
        return new JournalEvent(
                event.schemaVersion(),
                event.eventId(),
                event.seq(),
                event.occurredAt(),
                event.type(),
                event.executionRunId(),
                event.turnId(),
                event.required(),
                JsonUtils.getJsonCodec().toJson(data));
    }

    synchronized void consuming(List<String> signals) {
        signalsToApply.addAll(signals);
    }

    synchronized boolean hasUnsettledNativeTools(String turnId) {
        return toolEvents.hasUnsettledTools(turnId);
    }

    synchronized boolean unsettledNativeTool(String turnId, String callId) {
        return toolEvents.unsettled(turnId, callId);
    }

    @Override
    public synchronized long exportCursor(String sink) {
        return exportCursors.getOrDefault(sink, 0L);
    }

    @Override
    public synchronized void advanceExportCursor(String sink, long expected, long next) {
        if (exportCursor(sink) != expected)
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Export cursor moved for sink " + sink);
        exportCursors.put(sink, next);
    }

    @Override
    public synchronized Head head() {
        return head(
                recoveryPosition + cached.path("events").size(),
                cached.path("lastCommit").asText(null));
    }

    @Override
    public long recoveryPosition() {
        return recoveryPosition;
    }

    private Head head(long position, String commitId) {
        return new Head(
                FORMAT_VERSION,
                position,
                context.lease().epoch(),
                owner,
                context.lease().expiresAt(),
                commitId);
    }

    @Override
    public synchronized Writer acquire(String requested, Duration lease) {
        context.control();
        if (sealed.contains(requested) || (owner != null && !owner.equals(requested)))
            throw new DurableException(
                    DurableException.Code.FENCED, "Native writer is unavailable");
        owner = requested;
        return new Writer(owner, context.lease().epoch());
    }

    @Override
    public synchronized Head sealWriter(String requested) {
        sealed.add(requested);
        if (requested.equals(owner)) owner = null;
        return head();
    }

    private void checkWriter(Writer writer) {
        if (!writer.owner().equals(owner)
                || writer.epoch() != context.lease().epoch()
                || sealed.contains(writer.owner()))
            throw new DurableException(DurableException.Code.FENCED, "Stale native writer");
    }

    @Override
    public synchronized void renew(Writer writer, Duration lease) {
        // Lease renewal is owned by the outer runtime. A control check here would reject the
        // final flush after cancellation has fenced the attempt (stopped=true), which poisons
        // the recorder and prevents the closing checkpoint from ever being written. Writer
        // ownership is the only fencing this SPI needs.
        checkWriter(writer);
    }

    @Override
    public synchronized void release(Writer writer) {
        if (writer.owner().equals(owner)) owner = null;
    }

    @Override
    public synchronized Head commit(
            Writer writer, String batchId, long expected, List<JournalEvent> events) {
        return commit(writer, batchId, expected, events, TurnStatus.RUNNING, null, true);
    }

    private Head commit(
            Writer writer,
            String batchId,
            long expected,
            List<JournalEvent> events,
            TurnStatus turnStatus,
            String terminalError,
            boolean invocationFacts) {
        events = events.stream().map(this::capture).toList();
        String digest =
                DurableJson.hash(
                        Map.of(
                                "expected",
                                expected,
                                "events",
                                events,
                                "status",
                                turnStatus,
                                "error",
                                DurableJson.value(terminalError)));
        var previous = cached.path("receipts").get(batchId);
        if (previous != null) {
            if (!digest.equals(previous.path("digest").asText()))
                throw new DurableException(
                        DurableException.Code.CONFLICT, "Native batch content changed");
            return DurableJson.convert(previous.path("head"), Head.class);
        }
        checkWriter(writer);
        if (recoveryPosition + cached.path("events").size() != expected)
            throw new DurableException(DurableException.Code.CONFLICT, "Native sequence changed");
        var tools = new ArrayList<ToolCall>();
        var publicEvents = new ArrayList<EventInput>();
        var liveEvents = new ArrayList<LiveEventInput>();
        AgentScopeMessageEvents nextMessages;
        synchronized (presentation) {
            nextMessages = new AgentScopeMessageEvents(previews);
        }
        // A committed assistant message supersedes the Step's streamed preview. Replaying that
        // preview after a reconnect would deliver the same content a second time under the
        // stream id, while the committed message (and the history row built from it) uses
        // another id, so the client shows a duplicate bubble.
        boolean committedAssistant = false;
        var nextToolEvents = new AgentScopeToolEvents(toolEvents);
        RunChange runChange = null;
        var stepChanges = new ArrayList<StepChange>();
        var appliedCalls = new LinkedHashMap<String, RunStepRef>();
        long checkpointJournalPosition = 0;
        long seq = expected;
        for (var event : events) {
            int firstPublicEvent = publicEvents.size();
            JournalEventTypes.validate(event);
            if (event.seq() != ++seq)
                throw new DurableException(
                        DurableException.Code.CONFLICT, "Non-contiguous native batch");
            var data = event.data();
            if ("verification/result".equals(event.type()) && data.get("verification") != null) {
                var check =
                        JsonUtils.getJsonCodec()
                                .convertValue(data.get("verification"), TaskVerification.class);
                var evidence = check.binding();
                publicEvents.add(
                        new EventInput(
                                event.eventId(),
                                VerificationView.EVENT_TYPE,
                                DurableJson.value(
                                        new VerificationView(
                                                check.id(),
                                                check.requirementId(),
                                                check.actionId(),
                                                check.verifierId(),
                                                check.outcome().name(),
                                                evidence.taskId(),
                                                evidence.contractVersion(),
                                                evidence.subjectVersion(),
                                                check.recordedAt()))));
            }
            if ("input/applied".equals(event.type()) && initialInputId.equals(data.get("inputId")))
                publicEvents.add(initialInputApplication());
            if ("run/start".equals(event.type())) {
                runChange =
                        new RunChange(
                                event.executionRunId(),
                                RunStatus.RUNNING,
                                null,
                                null,
                                event.executionRunId().equals(context.plannedRunId()));
            } else if ("run/end".equals(event.type())) {
                var outcome = JsonUtils.getJsonCodec().convertValue(data, RunOutcome.class);
                RunStatus status =
                        switch (outcome.status()) {
                            case COMPLETED -> RunStatus.COMPLETED;
                            case FAILED -> RunStatus.FAILED;
                            case SUSPENDED, INTERRUPTED, CANCELLED -> RunStatus.STOPPED;
                        };
                runChange =
                        new RunChange(
                                event.executionRunId(),
                                status,
                                outcome.status().value(),
                                outcome.reason());
            } else if (Set.of("step/start", "step/phase", "step/end").contains(event.type())) {
                String outcome = (String) data.get("status");
                StepStatus status =
                        !"step/end".equals(event.type())
                                ? StepStatus.RUNNING
                                : Set.of("continued", "completed").contains(outcome)
                                        ? StepStatus.COMPLETED
                                        : "failed".equals(outcome)
                                                ? StepStatus.FAILED
                                                : StepStatus.STOPPED;
                stepChanges.add(
                        new StepChange(
                                event.executionRunId(),
                                (String) data.get("stepId"),
                                status,
                                StepPhase.valueOf((String) data.get("phase")),
                                (String) data.get("resumedFromStepId"),
                                outcome));
            }
            if ("interaction/requested".equals(event.type())
                    && "external_execution".equals(data.get("kind"))) {
                var call =
                        JsonUtils.getJsonCodec().convertValue(data.get("call"), ToolUseBlock.class);
                String executor = executors.get(call.getName());
                if (executor != null)
                    tools.add(
                            new ToolCall(
                                    call.getId(),
                                    executor,
                                    call.getName(),
                                    DurableJson.value(call.getInput()),
                                    bindings.containsKey(call.getName())
                                            ? bindings.get(call.getName()).digest()
                                            : null,
                                    new RunStepRef(
                                            event.executionRunId(), (String) data.get("stepId")),
                                    delegationContexts.get(call.getId())));
            }
            if ("interaction/requested".equals(event.type())
                    || "interaction/resolved".equals(event.type())) {
                String requestId = String.valueOf(data.get("requestId"));
                var view = new LinkedHashMap<String, Object>();
                view.put("id", DurableJson.hash(List.of(context.lease().turnId(), requestId)));
                view.put("requestId", requestId);
                view.put("turnId", context.lease().turnId());
                view.put("key", "interaction:" + requestId);
                view.put("kind", String.valueOf(data.get("kind")));
                boolean requested = "interaction/requested".equals(event.type());
                view.put(
                        "status",
                        requested
                                ? "pending"
                                : "cancelled".equals(data.get("status"))
                                        ? "cancelled"
                                        : "resolved");
                if (requested) {
                    var call =
                            JsonUtils.getJsonCodec()
                                    .convertValue(data.get("call"), ToolUseBlock.class);
                    view.put("call", Map.of("name", call.getName(), "arguments", call.getInput()));
                    view.put(
                            "automatic",
                            "external_execution".equals(data.get("kind"))
                                    && (executors.containsKey(call.getName())
                                            || data.containsKey("phaseBinding")));
                }
                publicEvents.add(
                        new EventInput(
                                event.eventId(),
                                requested ? "interaction.requested" : "interaction.resolved",
                                DurableJson.value(view)));
            }
            if ("state/checkpoint".equals(event.type())) {
                checkpointJournalPosition = event.seq();
                if (!unappliedToolCalls.isEmpty()) {
                    var nativeState = AgentState.fromJsonString((String) data.get("stateJson"));
                    for (var message : nativeState.getContext())
                        for (var result : message.getContentBlocks(ToolResultBlock.class))
                            if (unappliedToolCalls.contains(result.getId())
                                    && !result.isSuspended())
                                appliedCalls.putIfAbsent(
                                        result.getId(),
                                        invocationFacts
                                                ? new RunStepRef(
                                                        event.executionRunId(),
                                                        (String) data.get("stepId"))
                                                : null);
                }
            }
            var message = nextMessages.accept(event);
            if (message.durable() != null) {
                publicEvents.add(message.durable());
                // Only a Step-scoped committed assistant message supersedes a live preview.
                // An empty assistant yields Output.none(); a run/output is run-scoped and can
                // share its batch with other Steps' still-uncommitted previews. Clearing the
                // thread-wide live buffer for either would drop those previews on reconnect.
                if ("message/assistant".equals(event.type())) committedAssistant = true;
            }
            liveEvents.addAll(message.live());
            // Resolve the Step message id against the machine that just accepted this event:
            // a stopped partial must reconcile with the Step's live preview, and its request
            // may share this very batch.
            var modelEvent = modelEvent(event, nextMessages);
            if (modelEvent != null) publicEvents.add(firstPublicEvent, modelEvent);
            publicEvents.addAll(nextToolEvents.accept(event, nextMessages));
            var toolPreview = nextToolEvents.preview(event, context.lease().epoch());
            if (toolPreview != null) liveEvents.add(toolPreview);
            if (data.get("stepId") instanceof String stepId) {
                for (int i = firstPublicEvent; i < publicEvents.size(); i++) {
                    var output = publicEvents.get(i);
                    publicEvents.set(
                            i,
                            new EventInput(
                                    output.eventId(),
                                    output.type(),
                                    output.data(),
                                    event.executionRunId(),
                                    stepId));
                }
            }
        }
        for (var metadata : queuedResultMetadata.values())
            publicEvents.add(
                    new EventInput(
                            "x.result_metadata:"
                                    + metadata.runId()
                                    + ":"
                                    + DurableJson.hash(metadata.values()),
                            "x.result_metadata",
                            DurableJson.value(metadata.values()),
                            metadata.runId(),
                            null));
        var nativeEntries = events.stream().map(DurableJson::value).toList();
        Head result = head(seq, batchId);
        var observedResults =
                appliedCalls.entrySet().stream()
                        .map(
                                resultEntry ->
                                        new AppliedResult(
                                                TransactionalSessionBackend.executionId(
                                                        context.lease().thread(),
                                                        context.lease().turnId(),
                                                        resultEntry.getKey()),
                                                resultEntry.getValue()))
                        .toList();
        boolean hasCheckpoint = checkpointJournalPosition > 0;
        var consumed = hasCheckpoint ? List.copyOf(signalsToApply) : List.<String>of();
        JsonNode checkpoint = DurableJson.value(null);
        if (hasCheckpoint) {
            var metadata = new LinkedHashMap<String, Object>();
            metadata.put("format", AgentScopeCheckpointCodec.STATE_VERSION);
            metadata.put("position", seq);
            metadata.put("lastCommit", batchId);
            if (workspaceVersion != null) {
                metadata.put("workspaceTurn", context.lease().turnId());
                metadata.put("workspaceVersion", workspaceVersion);
            }
            checkpoint = DurableJson.value(metadata);
        }
        context.commit(
                new Commit(
                        "native:" + batchId,
                        context.commitRevision(),
                        checkpoint,
                        tools,
                        List.of(),
                        consumed,
                        publicEvents,
                        turnStatus,
                        null,
                        null,
                        terminalError,
                        new JournalAppend(
                                expected,
                                nativeEntries,
                                !hasCheckpoint,
                                observedResults,
                                checkpointJournalPosition),
                        runChange,
                        stepChanges));
        unappliedToolCalls.removeAll(appliedCalls.keySet());
        for (var tool : tools) unappliedToolCalls.add(tool.callId());
        cached.withArray("events").addAll(nativeEntries);
        cached.put("lastCommit", batchId);
        cached.withObject("/receipts")
                .set(batchId, DurableJson.value(Map.of("digest", digest, "head", result)));
        messages = nextMessages;
        synchronized (presentation) {
            for (var event : events) {
                previews.accept(event);
                toolPreviews.accept(event, previews);
            }
        }
        toolEvents = nextToolEvents;
        if (hasCheckpoint) signalsToApply.clear();
        queuedResultMetadata.clear();
        context.publish(liveEvents);
        if (committedAssistant) context.clearLiveMessages();
        return result;
    }

    private EventInput initialInputApplication() {
        var input =
                initialInput.isTextual()
                        ? Input.text(initialInput.asText())
                        : DurableJson.convert(initialInput, Input.class);
        return new EventInput(
                "input-applied:" + initialInputId,
                "input.applied",
                DurableJson.value(new Message("1", initialInputId, "user", input.content())));
    }

    private static TokenUsage usage(JsonNode value) {
        if (value == null || value.isNull()) return null;
        var details = new LinkedHashMap<String, Long>();
        // Core's optional primitive breakdowns use zero for unreported values; do not claim
        // these are known zeros. Main input/output totals are defined when ChatUsage is present.
        for (String name :
                List.of(
                        "cachedTokens",
                        "cacheCreationTokens",
                        "reasoningTokens",
                        "toolUsePromptTokens"))
            if (value.path(name).asLong() > 0) details.put(name, value.path(name).asLong());
        return new TokenUsage(
                value.required("inputTokens").asLong(),
                value.required("outputTokens").asLong(),
                details);
    }

    private static EventInput modelEvent(JournalEvent event, AgentScopeMessageEvents committed) {
        String type =
                switch (event.type()) {
                    case "request/prepared" -> "model.call.started";
                    case "model/end" -> "model.call.ended";
                    case "model/request_started" -> "model.request.started";
                    case "model/request_usage" -> "model.request.usage";
                    case "model/request_ended" -> "model.request.ended";
                    default -> null;
                };
        if (type == null) return null;
        var nativeData = DurableJson.value(event.data());
        var data = new LinkedHashMap<String, Object>();
        data.put("modelCallId", nativeData.required("modelCallId").asText());
        if (type.equals("model.call.started")) {
            data.put("model", nativeData.required("model").asText());
            data.put("purpose", nativeData.required("purpose").asText());
            data.put("iteration", nativeData.required("iteration").asInt());
            if (nativeData.path("collecting").asBoolean()) data.put("collecting", true);
            data.put("startedAt", event.occurredAt());
        } else if (type.equals("model.call.ended")) {
            data.put("status", nativeData.required("status").asText().toUpperCase(Locale.ROOT));
            data.put("endedAt", event.occurredAt());
            data.put("usage", usage(nativeData.get("usage")));
            // A stopped model call carries the assembled partial as one committed fact so a
            // reconnect can render it without replaying per-token deltas. The Step message id
            // lets the client reconcile it with the live preview it may already have shown.
            var outcome = nativeData.path(ModelCapture.OUTCOME);
            String partial = outcome.path("partial").path("text").asText(null);
            if (partial != null && !partial.isEmpty()) {
                String callId = nativeData.path("modelCallId").asText(null);
                String messageId = callId == null ? null : committed.stepMessageId(callId);
                var stopped = new LinkedHashMap<String, Object>();
                stopped.put("text", partial);
                stopped.put("interrupted", true);
                data.put("partial", stopped);
                // Top-level like message.completed so preview tracking reconciles by Step.
                if (messageId != null) data.put("messageId", messageId);
            }
        } else {
            data.put("requestId", nativeData.required("requestId").asText());
            if (type.equals("model.request.started")) {
                data.put("provider", nativeData.required("provider").asText());
                data.put("attempt", nativeData.required("attempt").asInt());
                data.put("startedAt", nativeData.required("startedAt").asLong());
            } else {
                data.put("usage", usage(nativeData.get("usage")));
                if (type.equals("model.request.ended")) {
                    data.put(
                            "status",
                            nativeData.required("status").asText().toUpperCase(Locale.ROOT));
                    data.put("endedAt", nativeData.required("endedAt").asLong());
                    data.put("durationMillis", nativeData.required("durationMillis").asLong());
                    data.put("usageComplete", nativeData.required("usageComplete").asBoolean());
                    data.put("errorType", nativeData.path("errorType").asText(null));
                }
            }
        }
        return new EventInput(
                event.eventId(),
                type,
                DurableJson.value(data),
                event.executionRunId(),
                nativeData.path("stepId").asText(null));
    }

    @Override
    public boolean observe(Writer writer, Observation observation) {
        if ("model/chunk".equals(observation.type())) return true;
        boolean thinking = "presentation/thinking".equals(observation.type());
        if (thinking && !thinkingPreviews) return true;
        if (completedRemoteStep != null
                && completedRemoteStep.equals(observation.data().get("stepId"))
                && observation.type().startsWith("presentation/")) return true;
        if (!thinking
                && !"presentation/text".equals(observation.type())
                && !"presentation/tool_arguments".equals(observation.type())
                && !"tool/chunk".equals(observation.type())) return false;
        if (!writer.owner().equals(owner) || writer.epoch() != context.lease().epoch()) return true;
        context.check();
        List<LiveEventInput> output;
        synchronized (presentation) {
            List<LiveEventInput> previewsForEvent;
            if ("tool/chunk".equals(observation.type())) {
                var preview = toolPreviews.preview(observation, writer.epoch());
                previewsForEvent = preview == null ? List.of() : List.of(preview);
            } else {
                previewsForEvent = previews.preview(observation).live();
            }
            output =
                    previewsForEvent.stream()
                            .map(
                                    event ->
                                            new LiveEventInput(
                                                    event.eventId(),
                                                    event.occurredAt(),
                                                    event.type(),
                                                    ((ObjectNode) event.data().deepCopy())
                                                            .put("ownerEpoch", writer.epoch())
                                                            .put(
                                                                    "previewSequence",
                                                                    ++previewSequence),
                                                    event.runId(),
                                                    event.stepId()))
                            .toList();
        }
        context.publish(output);
        return true;
    }

    synchronized String messageId(String turnId, Msg message) {
        return messages.messageId(turnId, message);
    }

    @Override
    public synchronized List<JournalEvent> readAfter(long after, int limit) {
        if (after < 0 || limit < 1) throw new IllegalArgumentException("Invalid native range");
        if (after < recoveryPosition)
            return context.journal(after, limit).stream()
                    .map(entry -> DurableJson.convert(entry, JournalEvent.class))
                    .toList();
        var events = cached.path("events");
        var result = new ArrayList<JournalEvent>();
        long offset = after - recoveryPosition;
        for (long i = offset; i < events.size() && result.size() < limit; i++)
            result.add(DurableJson.convert(events.get((int) i), JournalEvent.class));
        return List.copyOf(result);
    }

    /** Queues result metadata for the recorder's next commit; never appends its own batch. */
    synchronized void queueResultMetadata(String runId, Map<String, Object> values) {
        if (runId == null || values == null || values.isEmpty()) return;
        var merged = new LinkedHashMap<String, Object>();
        var previous = queuedResultMetadata.get(runId);
        if (previous != null) merged.putAll(previous.values());
        merged.putAll(values);
        queuedResultMetadata.put(runId, new QueuedResultMetadata(runId, merged));
    }

    /** Publishes metadata that arrived after the recorder's final commit. */
    synchronized void flushQueuedResultMetadata(String turnId) {
        if (turnId == null || queuedResultMetadata.isEmpty()) return;
        try {
            append(turnId, List.of(Map.entry(DurableEventSchemas.RESULT_METADATA, Map.of())));
        } catch (RuntimeException ignored) {
            // Optional metadata must not turn a completed invocation into a failure.
        }
    }

    void append(String turnId, List<Map.Entry<String, Object>> facts) {
        append(turnId, facts, TurnStatus.RUNNING, null);
    }

    /** Native settlement and the terminal task outcome share one Backend transaction. */
    synchronized void append(
            String turnId, List<Map.Entry<String, Object>> facts, TurnStatus status, String error) {
        append(turnId, facts, status, error, null);
    }

    /** Appends facts with an explicit run identity, for materialized results of an older run. */
    synchronized void append(
            String turnId,
            List<Map.Entry<String, Object>> facts,
            TurnStatus status,
            String error,
            String executionRunId) {
        var writer = acquire("adapter:" + UUID.randomUUID(), Duration.ofMinutes(1));
        try {
            long sequence = head().seq();
            var events = new ArrayList<JournalEvent>();
            for (var fact : facts)
                events.add(
                        new JournalEvent(
                                JournalEvent.SCHEMA_VERSION,
                                UUID.randomUUID().toString(),
                                ++sequence,
                                context.now(),
                                fact.getKey(),
                                executionRunId != null ? executionRunId : writer.owner(),
                                turnId,
                                true,
                                JsonUtils.getJsonCodec().toJson(fact.getValue())));
            commit(
                    writer,
                    UUID.randomUUID().toString(),
                    sequence - events.size(),
                    events,
                    status,
                    error,
                    false);
        } finally {
            release(writer);
            // Settlement and recovery facts are committed outside the recorder, so the sinks
            // are driven here; the export cursor keeps this idempotent.
            drainExports();
        }
    }
}
