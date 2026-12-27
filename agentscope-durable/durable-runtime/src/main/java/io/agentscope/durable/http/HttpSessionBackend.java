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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol.Endpoint;
import io.agentscope.durable.DurableTypes;
import io.agentscope.durable.DurableTypes.ActiveTurnCancellation;
import io.agentscope.durable.DurableTypes.CheckpointCandidate;
import io.agentscope.durable.DurableTypes.CheckpointMetadata;
import io.agentscope.durable.DurableTypes.CheckpointView;
import io.agentscope.durable.DurableTypes.CommandReceipt;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.ControlCommand;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.DelegationView;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.Failure;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.HistoryPage;
import io.agentscope.durable.DurableTypes.Interaction;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.JobCommandReceipt;
import io.agentscope.durable.DurableTypes.JobPage;
import io.agentscope.durable.DurableTypes.JobView;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.ModelCallPage;
import io.agentscope.durable.DurableTypes.ModelCallView;
import io.agentscope.durable.DurableTypes.RecoveryView;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.RunPage;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPage;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.StepPage;
import io.agentscope.durable.DurableTypes.StepView;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadPage;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ThreadView;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.ToolExecutionView;
import io.agentscope.durable.DurableTypes.TurnInputs;
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.DurableTypes.TurnProgress;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableUsage;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.Executor;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.ThreadState;
import io.agentscope.durable.TurnDispatch;
import io.agentscope.durable.TurnTaskGraph;
import io.agentscope.durable.store.ObjectStore.Reference;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

public final class HttpSessionBackend implements SessionBackend {
    private final DurableHttp transport;

    public HttpSessionBackend(URI endpoint) {
        this(new DurableHttp(endpoint));
    }

    public HttpSessionBackend(DurableHttp transport) {
        this.transport = transport;
    }

    private JsonNode call(String operation, Object... fields) {
        var payload = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) payload.put((String) fields[i], fields[i + 1]);
        return transport.call(Endpoint.BACKEND, operation, payload);
    }

    @Override
    public Capabilities capabilities() {
        return as(call("capabilities"), Capabilities.class);
    }

    private static <T> T as(JsonNode result, Class<T> type) {
        return DurableJson.convert(result, type);
    }

    @Override
    public SessionView create(SessionSpec definition) {
        return as(call("create", "definition", definition), SessionView.class);
    }

    @Override
    public SessionView session(SessionKey key) {
        return as(call("session", "session", key), SessionView.class);
    }

    @Override
    public ThreadView createThread(ThreadSpec specification) {
        return as(call("createThread", "definition", specification), ThreadView.class);
    }

    @Override
    public DurableUsage usage(
            SessionKey session,
            String threadId,
            String turnId,
            String runId,
            boolean includeTools) {
        return as(
                call(
                        "usage",
                        "session",
                        session,
                        "threadId",
                        threadId,
                        "turnId",
                        turnId,
                        "runId",
                        runId,
                        "includeTools",
                        includeTools),
                DurableUsage.class);
    }

    @Override
    public TurnTaskGraph taskGraph(ThreadKey key, String turnId) {
        return as(call("taskGraph", "thread", key, "turnId", turnId), TurnTaskGraph.class);
    }

    @Override
    public ThreadState.Stored threadState(ThreadKey key, String name) {
        return as(call("threadState", "thread", key, "name", name), ThreadState.Stored.class);
    }

    @Override
    public ThreadView thread(ThreadKey key) {
        return as(call("thread", "thread", key), ThreadView.class);
    }

    @Override
    public ThreadPage threads(SessionKey key, String cursor, int limit) {
        return as(
                call("threads", "session", key, "cursor", cursor, "limit", limit),
                ThreadPage.class);
    }

    @Override
    public SessionView closeSession(SessionKey key) {
        return as(call("closeSession", "session", key), SessionView.class);
    }

    @Override
    public ThreadView closeThread(ThreadKey key) {
        return as(call("closeThread", "thread", key), ThreadView.class);
    }

    @Override
    public SessionPage listSessions(String namespace, String cursor, int limit) {
        return as(
                call("listSessions", "namespace", namespace, "cursor", cursor, "limit", limit),
                SessionPage.class);
    }

    @Override
    public TurnPage turns(ThreadKey key, String cursor, int limit) {
        return as(call("turns", "thread", key, "cursor", cursor, "limit", limit), TurnPage.class);
    }

    @Override
    public HistoryPage history(ThreadKey key, String cursor, int limit) {
        return as(
                call("history", "thread", key, "cursor", cursor, "limit", limit),
                HistoryPage.class);
    }

    @Override
    public List<Interaction> answerableInteractions(ThreadKey key, String turnId) {
        return List.of(
                as(
                        call(
                                "interactions",
                                "thread",
                                key,
                                "turnId",
                                turnId,
                                "answerableOnly",
                                true),
                        Interaction[].class));
    }

    @Override
    public List<Interaction> interactions(ThreadKey key, String turnId) {
        return List.of(
                as(call("interactions", "thread", key, "turnId", turnId), Interaction[].class));
    }

    @Override
    public CommandReceipt control(ThreadKey key, ControlCommand command) {
        return as(call("control", "thread", key, "command", command), CommandReceipt.class);
    }

    @Override
    public ActiveTurnCancellation cancelActiveTurns(
            SessionKey session, String requestId, String threadId) {
        return as(
                call(
                        "cancelActiveTurns",
                        "session",
                        session,
                        "requestId",
                        requestId,
                        "threadId",
                        threadId),
                ActiveTurnCancellation.class);
    }

    @Override
    public Reference putObject(SessionKey session, byte[] bytes) {
        return transport.putObject(session, bytes);
    }

    @Override
    public byte[] readObject(SessionKey session, Reference reference) {
        return transport.readObject(session, reference);
    }

    @Override
    public TurnReceipt submit(ThreadKey session, String requestId, JsonNode input) {
        return as(
                call("submit", "thread", session, "requestId", requestId, "input", input),
                TurnReceipt.class);
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String requestId) {
        return Optional.ofNullable(
                as(call("admission", "thread", thread, "requestId", requestId), TurnReceipt.class));
    }

    @Override
    public List<SessionView> sessions(String after, int limit) {
        return List.copyOf(
                Arrays.asList(
                        as(call("sessions", "after", after, "limit", limit), SessionView[].class)));
    }

    @Override
    public List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit) {
        return List.of(
                as(call("ready", "harnesses", harnesses, "limit", limit), ThreadSpec[].class));
    }

    @Override
    public List<ThreadSpec> ready(SessionKey session, List<HarnessSelector> harnesses, int limit) {
        return List.of(
                as(
                        call("ready", "session", session, "harnesses", harnesses, "limit", limit),
                        ThreadSpec[].class));
    }

    @Override
    public TurnView turn(ThreadKey session, String turnId) {
        return as(call("turn", "thread", session, "turnId", turnId), TurnView.class);
    }

    @Override
    public TurnProgress turnProgress(ThreadKey session, String turnId) {
        return as(call("turnProgress", "thread", session, "turnId", turnId), TurnProgress.class);
    }

    @Override
    public RunView prepareRun(Lease lease, String requestId) {
        return as(call("prepareRun", "lease", lease, "requestId", requestId), RunView.class);
    }

    @Override
    public RunView run(ThreadKey session, String turnId, String runId) {
        return as(call("run", "thread", session, "turnId", turnId, "runId", runId), RunView.class);
    }

    @Override
    public RunPage runs(ThreadKey session, String turnId, String cursor, int limit) {
        return as(
                call("runs", "thread", session, "turnId", turnId, "cursor", cursor, "limit", limit),
                RunPage.class);
    }

    @Override
    public StepView step(ThreadKey session, String turnId, String runId, String stepId) {
        return as(
                call("step", "thread", session, "turnId", turnId, "runId", runId, "stepId", stepId),
                StepView.class);
    }

    @Override
    public StepPage steps(
            ThreadKey session, String turnId, String runId, String cursor, int limit) {
        return as(
                call(
                        "steps", "thread", session, "turnId", turnId, "runId", runId, "cursor",
                        cursor, "limit", limit),
                StepPage.class);
    }

    @Override
    public ModelCallView modelCall(
            ThreadKey thread, String turnId, String runId, String modelCallId) {
        return as(
                call(
                        "modelCall",
                        "thread",
                        thread,
                        "turnId",
                        turnId,
                        "runId",
                        runId,
                        "modelCallId",
                        modelCallId),
                ModelCallView.class);
    }

    @Override
    public ModelCallPage modelCalls(
            ThreadKey thread,
            String turnId,
            String runId,
            String stepId,
            String cursor,
            int limit) {
        return as(
                call(
                        "modelCalls",
                        "thread",
                        thread,
                        "turnId",
                        turnId,
                        "runId",
                        runId,
                        "stepId",
                        stepId,
                        "cursor",
                        cursor,
                        "limit",
                        limit),
                ModelCallPage.class);
    }

    @Override
    public Optional<Lease> claim(ThreadKey session, String owner, Duration duration) {
        return claimOutcome(session, owner, duration).ownership();
    }

    @Override
    public ClaimOutcome claimOutcome(ThreadKey session, String owner, Duration duration) {
        return claimOutcome(session, owner, duration, null);
    }

    @Override
    public ClaimOutcome claimOutcome(
            ThreadKey session,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy) {
        return as(
                call(
                        "claim",
                        "thread",
                        session,
                        "owner",
                        owner,
                        "duration",
                        duration.toMillis(),
                        "policy",
                        policy),
                ClaimOutcome.class);
    }

    @Override
    public ClaimOutcome claimForExecution(
            ThreadKey thread,
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy,
            HarnessAdapter.Features features) {
        if (dispatch != null)
            throw new UnsupportedOperationException("HTTP Backend cannot claim MQ dispatches");
        return as(
                call(
                        "claim",
                        "thread",
                        thread,
                        "owner",
                        owner,
                        "duration",
                        duration.toMillis(),
                        "policy",
                        policy,
                        "features",
                        features),
                ClaimOutcome.class);
    }

    @Override
    public void renew(Lease lease, Duration duration) {
        renewControl(lease, duration);
    }

    @Override
    public LeaseControl leaseControl(Lease lease) {
        return as(call("leaseControl", "lease", lease), LeaseControl.class);
    }

    @Override
    public TurnInputs pendingInputs(Lease lease) {
        return as(call("pendingInputs", "lease", lease), TurnInputs.class);
    }

    @Override
    public LeaseControl renewControl(Lease lease, Duration duration) {
        return as(
                call("renew", "lease", lease, "duration", duration.toMillis()), LeaseControl.class);
    }

    @Override
    public void release(Lease lease, Duration delay) {
        call("release", "lease", lease, "delay", delay.toMillis());
    }

    @Override
    public RecoveryView recordFailure(Lease lease, Failure failure) {
        return as(call("recordFailure", "lease", lease, "failure", failure), RecoveryView.class);
    }

    @Override
    public Frame frame(Lease lease) {
        return as(call("frame", "lease", lease), Frame.class);
    }

    @Override
    public CommitReceipt commit(Lease lease, Commit commit) {
        return as(call("commit", "lease", lease, "commit", commit), CommitReceipt.class);
    }

    @Override
    public List<JsonNode> journal(Lease lease, long after, int limit) {
        return List.of(
                as(
                        call("journal", "lease", lease, "after", after, "limit", limit),
                        JsonNode[].class));
    }

    @Override
    public Optional<CommitReceipt> receipt(ThreadKey session, String turnId, String commitId) {
        return Optional.ofNullable(
                as(
                        call("receipt", "thread", session, "turnId", turnId, "commitId", commitId),
                        CommitReceipt.class));
    }

    @Override
    public ToolExecution execution(ThreadKey session, String executionId) {
        return as(
                call("execution", "thread", session, "executionId", executionId),
                ToolExecution.class);
    }

    @Override
    public DelegationView delegate(ExecutionRequest parent, DelegationTarget target) {
        return as(
                call("delegate", "thread", parent.thread(), "request", parent, "target", target),
                DelegationView.class);
    }

    @Override
    public Optional<DelegationView> delegation(ExecutionRequest parent) {
        return Optional.ofNullable(
                as(
                        call("delegation", "thread", parent.thread(), "request", parent),
                        DelegationView.class));
    }

    @Override
    public DelegationView cancelDelegation(ExecutionRequest parent, String childTurnId) {
        return as(
                call(
                        "cancelDelegation",
                        "thread",
                        parent.thread(),
                        "request",
                        parent,
                        "childTurnId",
                        childTurnId),
                DelegationView.class);
    }

    @Override
    public JobView job(ThreadKey owner, String jobId, String turnId) {
        return as(call("job", "thread", owner, "jobId", jobId, "turnId", turnId), JobView.class);
    }

    @Override
    public JobPage jobs(ThreadKey owner, TurnStatus status, String cursor, int limit) {
        return as(
                call("jobs", "thread", owner, "status", status, "cursor", cursor, "limit", limit),
                JobPage.class);
    }

    @Override
    public JobCommandReceipt commandJob(ThreadKey owner, JobCommand command) {
        return as(call("commandJob", "thread", owner, "command", command), JobCommandReceipt.class);
    }

    @Override
    public ExecutionResult awaitJob(ExecutionRequest waiter, String jobId, long timeoutMillis) {
        return as(
                call(
                        "awaitJob",
                        "thread",
                        waiter.thread(),
                        "request",
                        waiter,
                        "jobId",
                        jobId,
                        "timeoutMillis",
                        timeoutMillis),
                ExecutionResult.class);
    }

    @Override
    public ToolExecution beginDispatch(
            Lease lease, String executionId, Executor.Capabilities capabilities) {
        return as(
                call(
                        "beginDispatch",
                        "lease",
                        lease,
                        "executionId",
                        executionId,
                        "capabilities",
                        capabilities),
                ToolExecution.class);
    }

    @Override
    public JsonNode resource(Lease lease, SessionResources.Request request) {
        return call("resource", "lease", lease, "request", request);
    }

    @Override
    public SessionResources.Snapshot resourceSnapshot(
            Lease lease, SessionResources.Version version) {
        return snapshotResponse(
                call("resourceSnapshot", "lease", lease, "version", version), version);
    }

    @Override
    public SessionResources.Snapshot resourceSnapshot(
            Lease lease, SessionResources.Version version, List<String> namespace) {
        var scope = SessionResources.Request.checkedNamespace(namespace);
        return selectedSnapshot(lease, version, scope)
                .orElseGet(() -> resourceSnapshot(lease, version).inNamespace(scope));
    }

    private Optional<SessionResources.Snapshot> selectedSnapshot(
            Lease lease, SessionResources.Version version, List<String> scope) {
        try {
            var snapshot =
                    snapshotResponse(
                            call(
                                    "resourceSnapshot",
                                    "lease",
                                    lease,
                                    "version",
                                    version,
                                    "namespace",
                                    scope),
                            version);
            // Servers that ignore the selection may include values outside the requested scope.
            return Optional.of(snapshot.inNamespace(scope));
        } catch (DurableException error) {
            // A strict durable.v1 server can reject the optional selection before dispatch.
            if (!rejectedRequest(error)) throw error;
            return Optional.empty();
        }
    }

    private static boolean rejectedRequest(DurableException error) {
        return error.code() == DurableException.Code.INVALID
                && "Value does not conform to Durable backendRequest".equals(error.getMessage());
    }

    @Override
    public Function<List<String>, SessionResources.Snapshot> pinnedResourceSnapshots(
            Lease lease, SessionResources.Version version) {
        Objects.requireNonNull(version);
        return new Function<>() {
            private volatile SessionResources.Snapshot full;

            @Override
            public SessionResources.Snapshot apply(List<String> namespace) {
                var scope = SessionResources.Request.checkedNamespace(namespace);
                if (full == null) {
                    var selected = selectedSnapshot(lease, version, scope);
                    if (selected.isPresent()) return selected.get();
                    synchronized (this) {
                        if (full == null) {
                            full = resourceSnapshot(lease, version);
                            return fromFull(scope);
                        }
                    }
                }
                // A new namespace must still fence a replaced lease. During cancellation
                // the original snapshot RPC decides whether this lease may continue reading.
                try {
                    if (!leaseControl(lease).cancellationRequested()) return fromFull(scope);
                } catch (DurableException error) {
                    if (!rejectedRequest(error)) throw error;
                }
                return resourceSnapshot(lease, version).inNamespace(scope);
            }

            private SessionResources.Snapshot fromFull(List<String> scope) {
                // Snapshot values contain mutable JSON; never hand out the retained body.
                return new SessionResources.Snapshot(
                        version,
                        full.values().stream()
                                .filter(item -> item.namespace().equals(scope))
                                .map(
                                        item ->
                                                new SessionResources.Value(
                                                        scope,
                                                        item.key(),
                                                        item.value(),
                                                        item.version()))
                                .toList());
            }
        };
    }

    private static SessionResources.Snapshot snapshotResponse(
            JsonNode result, SessionResources.Version requested) {
        var snapshot = as(result, SessionResources.Snapshot.class);
        if (requested != null && !requested.equals(snapshot.version()))
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE,
                    "Requested resource snapshot "
                            + requested
                            + " but received "
                            + snapshot.version());
        return snapshot;
    }

    @Override
    public List<SessionResources.Value> checkpointResources(ThreadKey session, long position) {
        return Arrays.asList(
                as(
                        call("checkpointResources", "thread", session, "position", position),
                        SessionResources.Value[].class));
    }

    @Override
    public void acceptExecutionEvent(ExecutionMessages.Event event) {
        call("acceptExecutionEvent", "thread", event.request().thread(), "event", event);
    }

    @Override
    public void acceptResult(Lease lease, String executionId, ExecutionResult result) {
        call(
                "acceptResult",
                "thread",
                lease.thread(),
                "lease",
                lease,
                "executionId",
                executionId,
                "result",
                result);
    }

    @Override
    public ToolExecutionView toolExecution(
            ThreadKey thread, String turnId, String callId, String executionId) {
        if ((callId == null) == (executionId == null))
            throw new DurableException(DurableException.Code.INVALID, "Select exactly one tool ID");
        return as(
                call(
                        "getToolExecution",
                        "thread",
                        thread,
                        "turnId",
                        turnId,
                        callId == null ? "executionId" : "callId",
                        callId == null ? executionId : callId),
                ToolExecutionView.class);
    }

    @Override
    public void acceptResult(ThreadKey session, String executionId, ExecutionResult result) {
        call("acceptResult", "thread", session, "executionId", executionId, "result", result);
    }

    @Override
    public void signal(ThreadKey session, String turnId, Signal signal) {
        call("signal", "thread", session, "turnId", turnId, "signal", signal);
    }

    @Override
    public void withdraw(ThreadKey session, String turnId, String signalId, String requestId) {
        call(
                "withdraw",
                "thread",
                session,
                "turnId",
                turnId,
                "signalId",
                signalId,
                "requestId",
                requestId);
    }

    @Override
    public void rejectNativeToolReconciliation(Lease lease, String signalId) {
        call("rejectNativeToolReconciliation", "lease", lease, "signalId", signalId);
    }

    @Override
    public void cancel(ThreadKey session, String turnId, String requestId) {
        call("cancel", "thread", session, "turnId", turnId, "requestId", requestId);
    }

    @Override
    public Snapshot snapshot(ThreadKey thread) {
        return as(call("snapshot", "thread", thread), Snapshot.class);
    }

    @Override
    public EventPage events(ThreadKey thread, String cursor, int limit) {
        return as(
                call("events", "thread", thread, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    @Override
    public List<ThreadResultDelivery> pendingThreadResults(int limit) {
        return List.of(
                as(call("pendingThreadResults", "limit", limit), ThreadResultDelivery[].class));
    }

    @Override
    public DispatchSchedule deliverThreadResult(ThreadResultDelivery delivery) {
        return as(
                call("deliverThreadResult", "thread", delivery.target(), "delivery", delivery),
                DispatchSchedule.class);
    }

    @Override
    public EventPage eventsBefore(ThreadKey thread, String cursor, int limit) {
        return as(
                call("eventsBefore", "thread", thread, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    @Override
    public void pruneEvents(ThreadKey thread, String cursor) {
        call("pruneEvents", "thread", thread, "throughCursor", cursor);
    }

    @Override
    public Snapshot snapshot(SessionKey session) {
        return as(call("snapshot", "session", session), Snapshot.class);
    }

    @Override
    public EventPage events(SessionKey session, String cursor, int limit) {
        return as(
                call("events", "session", session, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    @Override
    public EventPage eventsBefore(SessionKey session, String cursor, int limit) {
        return as(
                call("eventsBefore", "session", session, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    @Override
    public List<CheckpointCandidate> checkpointHistory(ThreadKey key, long after, int limit) {
        return List.of(
                as(
                        call("checkpointHistory", "thread", key, "after", after, "limit", limit),
                        CheckpointCandidate[].class));
    }

    @Override
    public List<CheckpointMetadata> checkpoints(ThreadKey session, long after, int limit) {
        return List.of(
                as(
                        call("checkpoints", "thread", session, "after", after, "limit", limit),
                        CheckpointMetadata[].class));
    }

    @Override
    public CheckpointView checkpoint(ThreadKey session, long position) {
        return as(
                call("checkpoint", "thread", session, "position", position), CheckpointView.class);
    }

    @Override
    public List<JsonNode> checkpointJournal(
            ThreadKey session, long position, long after, int limit) {
        return List.of(
                as(
                        call(
                                "checkpointJournal",
                                "thread",
                                session,
                                "position",
                                position,
                                "after",
                                after,
                                "limit",
                                limit),
                        JsonNode[].class));
    }

    @Override
    public CommitReceipt restore(Restoration restore) {
        return as(
                call("restore", "thread", restore.target().key(), "restoration", restore),
                CommitReceipt.class);
    }

    @Override
    public void pruneEvents(SessionKey session, String throughCursor) {
        call("pruneEvents", "session", session, "throughCursor", throughCursor);
    }
}
