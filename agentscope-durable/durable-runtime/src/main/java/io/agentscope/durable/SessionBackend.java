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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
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
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.JobCommandReceipt;
import io.agentscope.durable.DurableTypes.JobPage;
import io.agentscope.durable.DurableTypes.JobView;
import io.agentscope.durable.DurableTypes.JournalHead;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.ModelCallPage;
import io.agentscope.durable.DurableTypes.ModelCallView;
import io.agentscope.durable.DurableTypes.RecoveryView;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.RunPage;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionQuery;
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
import io.agentscope.durable.DurableTypes.TurnProgress;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.ObjectStore.Reference;
import io.agentscope.durable.store.RecordStore;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Blocking atomic session commands. Hosts execute these calls on worker threads. */
public interface SessionBackend extends AutoCloseable {
    /**
     * Local storage used to assemble colocated durable execution transports. Remote backends do not
     * expose it. Application code should configure the backend once and let DurableRuntime pass this
     * capability to managed executors.
     */
    record LocalStorage(RecordStore records, ObjectStore objects) {
        public LocalStorage {
            Objects.requireNonNull(records);
            Objects.requireNonNull(objects);
        }
    }

    default Optional<LocalStorage> localStorage() {
        return Optional.empty();
    }

    /** Optional committed push transport for this Session. */
    default SessionEventPush sessionEventPush(SessionKey session) {
        return null;
    }

    /**
     * Optional local access to change hints. This is wiring, not a remote protocol operation.
     * Readers and runtimes always retain polling as their source of truth.
     */
    default Wakeups wakeups() {
        return Wakeups.none();
    }

    /**
     * Use the returned backend for every writer, runtime, HTTP handler and observer.
     * Publishes after successful mutations, outside the transaction. Duplicate hints are allowed.
     * Closing it closes this backend, but not the caller-owned wakeup transport.
     */
    default SessionBackend withWakeups(Wakeups wakeups) {
        return withWakeups(wakeups, NotifyingSessionBackend::logFailure);
    }

    /** Replaces the notification provider. Notification failures do not undo acknowledged commits. */
    default SessionBackend withWakeups(Wakeups wakeups, BiConsumer<SessionKey, Throwable> errors) {
        return new NotifyingSessionBackend(this, wakeups, errors);
    }

    /** Capabilities describe the actual store, including when accessed over HTTP. */
    record Capabilities(
            String protocolVersion,
            String storage,
            boolean durable,
            boolean sharedAcrossHosts,
            boolean atomicCheckpointAndIntent,
            boolean fencedOwnership,
            boolean durableWaits,
            boolean eventReplay,
            boolean messageDrivenScheduling) {}

    Capabilities capabilities();

    SessionView create(SessionSpec specification);

    ThreadView createThread(ThreadSpec specification);

    /** Read committed consumption in one scope. Model admission skips tool projections. */
    DurableUsage usage(
            SessionKey session, String threadId, String turnId, String runId, boolean includeTools);

    TurnTaskGraph taskGraph(ThreadKey key, String turnId);

    ThreadState.Stored threadState(ThreadKey key, String name);

    ThreadView thread(ThreadKey key);

    ThreadPage threads(SessionKey session, String cursor, int limit);

    SessionView closeSession(SessionKey session);

    ThreadView closeThread(ThreadKey thread);

    SessionView session(SessionKey key);

    DurableTypes.SessionPage listSessions(String namespace, String cursor, int limit);

    /** Backends without user filtering must never return an unfiltered page for a user. */
    default DurableTypes.SessionPage listSessions(SessionQuery query) {
        if (query.userId() != null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "User-scoped Session listing is not supported");
        return listSessions(query.namespace(), query.cursor(), query.limit());
    }

    DurableTypes.TurnPage turns(ThreadKey session, String cursor, int limit);

    /** Newest first across the Session, strictly before the supplied cursor. */
    default DurableTypes.TurnPage turnsBefore(SessionKey session, String cursor, int limit) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE,
                "Reverse Session Turn listing is not supported");
    }

    /** Newest first in one Thread, strictly before the supplied cursor. */
    default DurableTypes.TurnPage turnsBefore(ThreadKey thread, String cursor, int limit) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Reverse Thread Turn listing is not supported");
    }

    DurableTypes.HistoryPage history(ThreadKey session, String cursor, int limit);

    List<DurableTypes.Interaction> interactions(ThreadKey session, String turnId);

    /** Pending interactions that can still accept a manual response in this snapshot. */
    default List<DurableTypes.Interaction> answerableInteractions(ThreadKey key, String turnId) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Answerable interactions are not supported");
    }

    DurableTypes.CommandReceipt control(ThreadKey session, DurableTypes.ControlCommand command);

    ActiveTurnCancellation cancelActiveTurns(SessionKey session, String requestId, String threadId);

    /** Stages private bytes; the reference is scoped and verified on read. */
    Reference putObject(SessionKey session, byte[] bytes);

    byte[] readObject(SessionKey session, Reference reference);

    TurnReceipt submit(ThreadKey session, String requestId, JsonNode input);

    /** Host admission facts written alongside the accepted input, without external I/O. */
    @FunctionalInterface
    interface AdmissionPolicy {
        void check(RecordStore.Transaction transaction, TurnReceipt receipt);
    }

    default TurnReceipt submit(
            ThreadKey thread, String requestId, JsonNode input, AdmissionPolicy policy) {
        return submitUpdate(thread, requestId, input, Duration.ZERO, policy).receipt();
    }

    record SubmissionUpdate(
            TurnReceipt receipt, DispatchSchedule schedule, boolean firstPublication) {}

    default SubmissionUpdate submitUpdate(
            ThreadKey thread,
            String requestId,
            JsonNode input,
            Duration publicationGrace,
            AdmissionPolicy policy) {
        if (policy != null)
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Local admission storage required");
        var receipt = submit(thread, requestId, input);
        return new SubmissionUpdate(receipt, dispatchSchedule(thread).orElse(null), false);
    }

    Optional<TurnReceipt> admission(ThreadKey thread, String requestId);

    List<SessionView> sessions(String after, int limit);

    /** Ready candidates are ordered by storage time, not Session enumeration order. */
    List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit);

    /** Optional Session-scoped discovery for notifications. */
    default List<ThreadSpec> ready(SessionKey session, List<HarnessSelector> harnesses, int limit) {
        return List.of();
    }

    TurnView turn(ThreadKey session, String turnId);

    TurnProgress turnProgress(ThreadKey session, String turnId);

    /** Prepare exactly one invocation; retry the same request ID after an uncertain response. */
    RunView prepareRun(Lease lease, String requestId);

    RunView run(ThreadKey session, String turnId, String runId);

    RunPage runs(ThreadKey session, String turnId, String cursor, int limit);

    StepView step(ThreadKey session, String turnId, String runId, String stepId);

    StepPage steps(ThreadKey session, String turnId, String runId, String cursor, int limit);

    ModelCallView modelCall(ThreadKey thread, String turnId, String runId, String modelCallId);

    /** Null stepId selects all calls in the Run, including auxiliary calls outside a Step. */
    ModelCallPage modelCalls(
            ThreadKey thread, String turnId, String runId, String stepId, String cursor, int limit);

    Optional<Lease> claim(ThreadKey session, String owner, Duration duration);

    enum ClaimStatus {
        ACQUIRED,
        REUSED,
        NO_WORK,
        LEASE_HELD,
        NOT_DUE,
        WAITING,
        STALE_DISPATCH,
        UNKNOWN
    }

    /** Recovery coordinates captured atomically with the ownership claim. */
    record ClaimPosition(
            long now, JournalHead journalHead, SessionResources.Version resourceVersion) {}

    /** A committed ownership decision, before loading the recovery frame. */
    record ClaimOutcome(
            ClaimStatus status, Lease lease, Long discoveryDelayMillis, ClaimPosition position) {
        static ClaimOutcome unavailable(ClaimStatus status) {
            return new ClaimOutcome(status, null, null, null);
        }

        public Optional<Lease> ownership() {
            return Optional.ofNullable(lease);
        }
    }

    /** Loads the leased Thread after handoff, using the journal and workspace positions at claim. */
    default Frame recover(ClaimOutcome claimed) {
        var frame = frame(claimed.lease());
        var position = claimed.position();
        if (!position.journalHead().equals(frame.journalHead())) {
            throw new DurableException(
                    DurableException.Code.FENCED, "Journal position changed after claim");
        }
        return frame.atResourceVersion(position.resourceVersion());
    }

    default ClaimOutcome claimOutcome(ThreadKey thread, String owner, Duration duration) {
        throw new UnsupportedOperationException("This backend does not host execution");
    }

    default ClaimOutcome claimOutcome(TurnDispatch dispatch, String owner, Duration duration) {
        throw new UnsupportedOperationException("This backend does not host execution");
    }

    /** Claims using the recovery policy pinned when a Turn first starts. */
    default ClaimOutcome claimOutcome(
            ThreadKey thread, String owner, Duration duration, DurableTypes.RecoveryPolicy policy) {
        return claimOutcome(thread, owner, duration);
    }

    default ClaimOutcome claimOutcome(
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy) {
        return claimOutcome(dispatch, owner, duration);
    }

    /** Persist the execution host's guarantees in the same transaction that activates a Turn.
     * Custom stores must support this contract before hosting adapters with restricted features.
     */
    default ClaimOutcome claimForExecution(
            ThreadKey thread,
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy,
            HarnessAdapter.Features features) {
        if (!features.supplementalInputs() || !features.modelAccounting())
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Backend does not support restricted Harness features");
        return dispatch == null
                ? claimOutcome(thread, owner, duration, policy)
                : claimOutcome(dispatch, owner, duration, policy);
    }

    /** Indexed backlog of dispatches whose publication is not yet confirmed. */
    default List<TurnDispatch> pendingDispatches(int limit) {
        throw new UnsupportedOperationException("Turn dispatch is not supported");
    }

    default Optional<TurnDispatch> pendingDispatch(ThreadKey key) {
        throw new UnsupportedOperationException("Turn dispatch is not supported");
    }

    /** A publication delay measured using the same storage clock that governs claims. */
    record DispatchSchedule(
            TurnDispatch dispatch,
            long delayMillis,
            @JsonIgnore long reservedUntil,
            @JsonIgnore boolean leaseExpiry) {
        public DispatchSchedule(TurnDispatch dispatch, long delayMillis) {
            this(dispatch, delayMillis, 0, false);
        }

        public DispatchSchedule(TurnDispatch dispatch, long delayMillis, long reservedUntil) {
            this(dispatch, delayMillis, reservedUntil, false);
        }
    }

    default Optional<DispatchSchedule> dispatchSchedule(ThreadKey thread) {
        return Optional.empty();
    }

    /** The currently leased Turn identity, for optional directed control notifications. */
    default Optional<TurnSignal> ownerSignal(ThreadKey thread, String turnId) {
        return Optional.empty();
    }

    record ControlUpdate(CommandReceipt receipt, TurnSignal signal, DispatchSchedule schedule) {}

    /** The receipt and owner notice describe the same committed mutation when available. */
    default ControlUpdate controlUpdate(ThreadKey thread, ControlCommand command) {
        var receipt = control(thread, command);
        return new ControlUpdate(receipt, null, dispatchSchedule(thread).orElse(null));
    }

    /** Atomically reserves a publication attempt and schedules retry if confirmation is lost. */
    default boolean reserveDispatch(TurnDispatch dispatch, Duration retry) {
        return reserveDispatch(dispatch, retry, 0) > 0;
    }

    /** Reserve due work (expectedUntil = 0), or extend the exact attempt while queued locally. */
    default long reserveDispatch(TurnDispatch dispatch, Duration retry, long expectedUntil) {
        throw new UnsupportedOperationException("Turn dispatch is not supported");
    }

    /** Removes a broker-confirmed publication from the backlog without invalidating delivery. */
    default void confirmDispatch(TurnDispatch dispatch) {
        throw new UnsupportedOperationException("Turn dispatch is not supported");
    }

    /** Claims only the Turn and generation identified by this delivery. */
    default Optional<Lease> claim(TurnDispatch dispatch, String owner, Duration duration) {
        throw new UnsupportedOperationException("Turn dispatch is not supported");
    }

    void renew(Lease lease, Duration duration);

    /** Read only the current owner's fenced state. */
    LeaseControl leaseControl(Lease lease);

    /** Renew and return the committed control state. */
    LeaseControl renewControl(Lease lease, Duration duration);

    void release(Lease lease, Duration delay);

    default DispatchSchedule releaseUpdate(Lease lease, Duration delay) {
        release(lease, delay);
        return null;
    }

    /** Record at most one failure per lease epoch; replaying the same report returns its receipt. */
    RecoveryView recordFailure(Lease lease, Failure failure);

    Frame frame(Lease lease);

    /** Read the current controls and pending user inputs under the same lease validation. */
    TurnInputs pendingInputs(Lease lease);

    CommitReceipt commit(Lease lease, Commit commit);

    record CommitUpdate(
            CommitReceipt receipt,
            DispatchSchedule schedule,
            ThreadResultDelivery delivery,
            boolean firstPublication) {
        public CommitUpdate(
                CommitReceipt receipt, DispatchSchedule schedule, ThreadResultDelivery delivery) {
            this(receipt, schedule, delivery, false);
        }

        public CommitUpdate(CommitReceipt receipt, DispatchSchedule schedule) {
            this(receipt, schedule, null);
        }
    }

    /** Route and identity of a terminal child result durably staged by the source Thread. */
    record ThreadResultDelivery(ThreadKey source, String turnId, ThreadKey target) {
        public ThreadResultDelivery {
            if (source == null
                    || target == null
                    || !source.session().equals(target.session())
                    || source.equals(target))
                throw new DurableException(
                        DurableException.Code.INVALID, "Invalid child result route");
            DurableJson.text(turnId, "turnId");
        }
    }

    List<ThreadResultDelivery> pendingThreadResults(int limit);

    DispatchSchedule deliverThreadResult(ThreadResultDelivery delivery);

    default CommitUpdate commitUpdate(Lease lease, Commit commit) {
        return new CommitUpdate(commit(lease, commit), null);
    }

    /** Lets a transport reserve the new ready head in the commit that makes it eligible. */
    default CommitUpdate commitUpdate(Lease lease, Commit commit, Duration publicationGrace) {
        return commitUpdate(lease, commit);
    }

    /** Native journal entries after an exclusive position; reading requires current ownership. */
    List<JsonNode> journal(Lease lease, long after, int limit);

    /**
     * Reads the immutable range captured by a successful claim. In-process callers must use the
     * head from that claim. Backends that cross a trust boundary can use the live lease read.
     */
    default List<JsonNode> replayJournal(Lease lease, JournalHead head, long after, int limit) {
        return journal(lease, after, limit);
    }

    Optional<CommitReceipt> receipt(ThreadKey session, String turnId, String commitId);

    /** Private persisted intent for host authorization; never creates or dispatches an operation. */
    ToolExecution execution(ThreadKey session, String executionId);

    default ToolExecution beginDispatch(Lease lease, String executionId) {
        return beginDispatch(lease, executionId, null);
    }

    ToolExecution beginDispatch(
            Lease lease, String executionId, Executor.Capabilities capabilities);

    /** A public projection selected by exactly one of its IDs, scoped to the named Turn. */
    ToolExecutionView toolExecution(
            ThreadKey thread, String turnId, String callId, String executionId);

    /** Atomically freeze the parent/child mapping and admit one child Turn. */
    DelegationView delegate(ExecutionRequest parent, DelegationTarget target);

    Optional<DelegationView> delegation(ExecutionRequest parent);

    /** Read an admitted detached job in its originating Thread. */
    default JobView job(ThreadKey owner, String jobId) {
        return job(owner, jobId, null);
    }

    JobView job(ThreadKey owner, String jobId, String turnId);

    JobPage jobs(ThreadKey owner, TurnStatus status, String cursor, int limit);

    JobCommandReceipt commandJob(ThreadKey owner, JobCommand command);

    /** Observe or register a durable wait for a detached job. */
    ExecutionResult awaitJob(ExecutionRequest waiter, String jobId, long timeoutMillis);

    /** A missing delegation becomes a cancellation tombstone, without creating a child. */
    DelegationView cancelDelegation(ExecutionRequest parent, String childTurnId);

    JsonNode resource(Lease lease, SessionResources.Request request);

    /** Load one committed workspace view. A null version selects the current view. */
    SessionResources.Snapshot resourceSnapshot(Lease lease, SessionResources.Version version);

    List<SessionResources.Value> checkpointResources(ThreadKey session, long position);

    void acceptExecutionEvent(ExecutionMessages.Event event);

    /** Stages a local transport batch with the fenced dispatch markers in the same Thread write. */
    default <T> T stageExecutionBatch(
            Lease lease,
            List<ExecutionRequest> requests,
            Executor.Capabilities capabilities,
            BiFunction<RecordStore.Transaction, List<ExecutionRequest>, T> stage) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Local dispatch storage required");
    }

    /** Persist an outbox cancellation and its event wait in the same fenced Thread write. */
    default <T> T stageExecutionCancellation(
            Lease lease, ExecutionRequest request, Function<RecordStore.Transaction, T> stage) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Local cancellation storage required");
    }

    record ExecutionUpdate(List<ExecutionMessages.Event> accepted, DispatchSchedule schedule) {}

    /** Commits transport receipt progress and applies its contiguous events in one Thread write. */
    default ExecutionUpdate acceptExecutionEvents(
            ThreadKey thread,
            Function<RecordStore.Transaction, List<ExecutionMessages.Event>> receive) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Local execution storage required");
    }

    void acceptResult(ThreadKey session, String executionId, ExecutionResult result);

    /** Persist a nonterminal direct executor observation under the active Brain lease. */
    void acceptResult(Lease lease, String executionId, ExecutionResult result);

    void signal(ThreadKey session, String turnId, Signal signal);

    /** Withdrawal wins only before the input is atomically applied to native state. */
    void withdraw(ThreadKey session, String turnId, String signalId, String requestId);

    /** The current lease holder may reject host evidence that cannot resolve the parked Turn. */
    void rejectNativeToolReconciliation(Lease lease, String signalId);

    void cancel(ThreadKey session, String turnId, String requestId);

    Snapshot snapshot(SessionKey session);

    Snapshot snapshot(ThreadKey thread);

    EventPage events(SessionKey session, String cursor, int limit);

    EventPage events(ThreadKey thread, String cursor, int limit);

    EventPage eventsBefore(SessionKey session, String cursor, int limit);

    EventPage eventsBefore(ThreadKey thread, String cursor, int limit);

    List<CheckpointMetadata> checkpoints(ThreadKey session, long after, int limit);

    /** Inspect settlement and binding in storage. The serving Runtime also checks its restorers. */
    default List<CheckpointCandidate> checkpointHistory(ThreadKey key, long after, int limit) {
        throw new DurableException(
                DurableException.Code.INCOMPATIBLE, "Checkpoint eligibility is not supported");
    }

    CheckpointView checkpoint(ThreadKey session, long position);

    List<JsonNode> checkpointJournal(ThreadKey session, long position, long after, int limit);

    CommitReceipt restore(Restoration restoration);

    /** Retain the projection while removing an acknowledged event prefix. */
    void pruneEvents(SessionKey session, String throughCursor);

    void pruneEvents(ThreadKey thread, String throughCursor);

    @Override
    default void close() {}
}
