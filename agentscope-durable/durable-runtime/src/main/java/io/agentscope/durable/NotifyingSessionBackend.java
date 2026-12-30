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
import io.agentscope.durable.DurableTypes.JobAction;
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
import io.agentscope.durable.DurableTypes.SessionPage;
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
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.DurableTypes.TurnProgress;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.ObjectStore.Reference;
import io.agentscope.durable.store.RecordStore;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Publishes only after a backend acknowledges a mutation; hints never change its outcome. */
final class NotifyingSessionBackend implements SessionBackend {
    private final SessionBackend delegate;
    private final Wakeups wakeups;
    private final BiConsumer<SessionKey, Throwable> errors;

    NotifyingSessionBackend(
            SessionBackend delegate, Wakeups wakeups, BiConsumer<SessionKey, Throwable> errors) {
        this.delegate = Objects.requireNonNull(delegate);
        this.wakeups = Objects.requireNonNull(wakeups);
        this.errors = Objects.requireNonNull(errors);
    }

    @Override
    public SessionBackend withWakeups(
            Wakeups replacement, BiConsumer<SessionKey, Throwable> replacementErrors) {
        return new NotifyingSessionBackend(delegate, replacement, replacementErrors);
    }

    static void logFailure(SessionKey session, Throwable error) {
        System.getLogger(NotifyingSessionBackend.class.getName())
                .log(
                        System.Logger.Level.WARNING,
                        "Durable wakeup failed; polling remains active",
                        error);
    }

    private void changed(ThreadKey thread) {
        try {
            if (wakeups instanceof TurnScheduler scheduler) scheduler.changed(delegate, thread);
            else wakeups.publish(thread);
        } catch (RuntimeException error) {
            report(thread.session(), error);
        }
    }

    private void controlChanged(ThreadKey thread, String turnId) {
        try {
            if (wakeups instanceof TurnScheduler scheduler)
                scheduler.controlChanged(delegate, thread, turnId);
            else wakeups.publish(thread);
        } catch (RuntimeException error) {
            report(thread.session(), error);
        }
    }

    private void notifyThreadResult(ThreadResultDelivery delivery) {
        try {
            if (wakeups instanceof TurnScheduler scheduler) scheduler.threadResultReady(delivery);
            else deliverThreadResult(delivery);
        } catch (RuntimeException error) {
            report(delivery.target().session(), error);
        }
    }

    @Override
    public List<ThreadResultDelivery> pendingThreadResults(int limit) {
        return delegate.pendingThreadResults(limit);
    }

    @Override
    public DispatchSchedule deliverThreadResult(ThreadResultDelivery delivery) {
        var schedule = delegate.deliverThreadResult(delivery);
        changed(delivery.target(), schedule);
        return schedule;
    }

    private void changed(ThreadKey thread, DispatchSchedule schedule) {
        try {
            if (wakeups instanceof TurnScheduler scheduler)
                scheduler.changed(delegate, thread, schedule);
            else wakeups.publish(thread);
        } catch (RuntimeException error) {
            report(thread.session(), error);
        }
    }

    private void changed(SessionKey session) {
        try {
            wakeups.publish(session);
        } catch (RuntimeException error) {
            report(session, error);
        }
    }

    private void report(SessionKey session, RuntimeException error) {
        try {
            errors.accept(session, error);
        } catch (RuntimeException reportingError) {
            logFailure(session, reportingError);
        }
    }

    @Override
    public SessionEventPush sessionEventPush(SessionKey session) {
        return delegate.sessionEventPush(session);
    }

    @Override
    public Wakeups wakeups() {
        return wakeups;
    }

    @Override
    public Capabilities capabilities() {
        var capabilities = delegate.capabilities();
        if (!(wakeups instanceof TurnScheduler)) return capabilities;
        return new Capabilities(
                capabilities.protocolVersion(),
                capabilities.storage(),
                capabilities.durable(),
                capabilities.sharedAcrossHosts(),
                capabilities.atomicCheckpointAndIntent(),
                capabilities.fencedOwnership(),
                capabilities.durableWaits(),
                capabilities.eventReplay(),
                true);
    }

    @Override
    public SessionView create(SessionSpec definition) {
        var result = delegate.create(definition);
        changed(definition.key());
        return result;
    }

    @Override
    public SessionView session(SessionKey key) {
        return delegate.session(key);
    }

    @Override
    public ThreadView createThread(ThreadSpec specification) {
        var result = delegate.createThread(specification);
        changed(specification.key(), null);
        return result;
    }

    @Override
    public DurableUsage usage(
            SessionKey session,
            String threadId,
            String turnId,
            String runId,
            boolean includeTools) {
        return delegate.usage(session, threadId, turnId, runId, includeTools);
    }

    @Override
    public TurnTaskGraph taskGraph(ThreadKey key, String turnId) {
        return delegate.taskGraph(key, turnId);
    }

    @Override
    public ThreadState.Stored threadState(ThreadKey key, String name) {
        return delegate.threadState(key, name);
    }

    @Override
    public ThreadView thread(ThreadKey key) {
        return delegate.thread(key);
    }

    @Override
    public ThreadPage threads(SessionKey key, String cursor, int limit) {
        return delegate.threads(key, cursor, limit);
    }

    @Override
    public SessionView closeSession(SessionKey key) {
        var result = delegate.closeSession(key);
        changed(key);
        return result;
    }

    @Override
    public ThreadView closeThread(ThreadKey key) {
        var result = delegate.closeThread(key);
        changed(key, null);
        return result;
    }

    @Override
    public SessionPage listSessions(String namespace, String cursor, int limit) {
        return delegate.listSessions(namespace, cursor, limit);
    }

    @Override
    public SessionPage listSessions(SessionQuery query) {
        return delegate.listSessions(query);
    }

    @Override
    public TurnPage turnsBefore(SessionKey session, String cursor, int limit) {
        return delegate.turnsBefore(session, cursor, limit);
    }

    @Override
    public TurnPage turnsBefore(ThreadKey thread, String cursor, int limit) {
        return delegate.turnsBefore(thread, cursor, limit);
    }

    @Override
    public TurnPage turns(ThreadKey key, String cursor, int limit) {
        return delegate.turns(key, cursor, limit);
    }

    @Override
    public HistoryPage history(ThreadKey key, String cursor, int limit) {
        return delegate.history(key, cursor, limit);
    }

    @Override
    public List<Interaction> answerableInteractions(ThreadKey key, String turnId) {
        return delegate.answerableInteractions(key, turnId);
    }

    @Override
    public List<Interaction> interactions(ThreadKey key, String turnId) {
        return delegate.interactions(key, turnId);
    }

    @Override
    public CommandReceipt control(ThreadKey key, ControlCommand command) {
        return controlUpdate(key, command).receipt();
    }

    @Override
    public ControlUpdate controlUpdate(ThreadKey key, ControlCommand command) {
        var update = delegate.controlUpdate(key, command);
        var result = update.receipt();
        if ("accepted".equals(result.status())) {
            try {
                if (wakeups instanceof TurnScheduler scheduler) {
                    if (update.signal() == null)
                        scheduler.changed(delegate, key, update.schedule());
                    else scheduler.controlChanged(delegate, update.signal(), update.schedule());
                } else wakeups.publish(key);
            } catch (RuntimeException error) {
                report(key.session(), error);
            }
        }
        return update;
    }

    @Override
    public ActiveTurnCancellation cancelActiveTurns(
            SessionKey session, String requestId, String threadId) {
        var result = delegate.cancelActiveTurns(session, requestId, threadId);
        changed(session);
        for (var target : result.targets())
            controlChanged(new ThreadKey(session, target.threadId()), target.turnId());
        return result;
    }

    @Override
    public Reference putObject(SessionKey session, byte[] bytes) {
        return delegate.putObject(session, bytes);
    }

    @Override
    public byte[] readObject(SessionKey session, Reference reference) {
        return delegate.readObject(session, reference);
    }

    @Override
    public TurnReceipt submit(ThreadKey session, String requestId, JsonNode input) {
        return submit(session, requestId, input, null);
    }

    @Override
    public TurnReceipt submit(
            ThreadKey session, String requestId, JsonNode input, AdmissionPolicy policy) {
        var grace =
                wakeups instanceof TurnScheduler scheduler
                        ? scheduler.initialPublicationGrace()
                        : Duration.ZERO;
        return submitUpdate(session, requestId, input, grace, policy).receipt();
    }

    @Override
    public SubmissionUpdate submitUpdate(
            ThreadKey session,
            String requestId,
            JsonNode input,
            Duration publicationGrace,
            AdmissionPolicy policy) {
        var update = delegate.submitUpdate(session, requestId, input, publicationGrace, policy);
        if (wakeups instanceof TurnScheduler scheduler) {
            try {
                if (update.firstPublication())
                    scheduler.submitted(delegate, session, update.schedule());
                else scheduler.changed(delegate, session, update.schedule());
            } catch (RuntimeException error) {
                report(session.session(), error);
            }
        } else changed(session);
        return update;
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String requestId) {
        return delegate.admission(thread, requestId);
    }

    @Override
    public List<SessionView> sessions(String after, int limit) {
        return delegate.sessions(after, limit);
    }

    @Override
    public List<ThreadSpec> ready(List<HarnessSelector> harnesses, int limit) {
        return delegate.ready(harnesses, limit);
    }

    @Override
    public List<ThreadSpec> ready(SessionKey session, List<HarnessSelector> harnesses, int limit) {
        return delegate.ready(session, harnesses, limit);
    }

    @Override
    public TurnView turn(ThreadKey session, String turnId) {
        return delegate.turn(session, turnId);
    }

    @Override
    public TurnProgress turnProgress(ThreadKey session, String turnId) {
        return delegate.turnProgress(session, turnId);
    }

    @Override
    public RunView prepareRun(Lease lease, String requestId) {
        var view = delegate.prepareRun(lease, requestId);
        changed(lease.session());
        return view;
    }

    @Override
    public RunView run(ThreadKey session, String turnId, String runId) {
        return delegate.run(session, turnId, runId);
    }

    @Override
    public RunPage runs(ThreadKey session, String turnId, String cursor, int limit) {
        return delegate.runs(session, turnId, cursor, limit);
    }

    @Override
    public StepView step(ThreadKey session, String turnId, String runId, String stepId) {
        return delegate.step(session, turnId, runId, stepId);
    }

    @Override
    public StepPage steps(
            ThreadKey session, String turnId, String runId, String cursor, int limit) {
        return delegate.steps(session, turnId, runId, cursor, limit);
    }

    @Override
    public ModelCallView modelCall(
            ThreadKey thread, String turnId, String runId, String modelCallId) {
        return delegate.modelCall(thread, turnId, runId, modelCallId);
    }

    @Override
    public ModelCallPage modelCalls(
            ThreadKey thread,
            String turnId,
            String runId,
            String stepId,
            String cursor,
            int limit) {
        return delegate.modelCalls(thread, turnId, runId, stepId, cursor, limit);
    }

    @Override
    public Optional<Lease> claim(ThreadKey session, String owner, Duration duration) {
        var lease = delegate.claim(session, owner, duration);
        if (lease.isPresent()) changed(session.session());
        return lease;
    }

    @Override
    public Optional<Lease> claim(TurnDispatch dispatch, String owner, Duration duration) {
        var lease = delegate.claim(dispatch, owner, duration);
        if (lease.isPresent()) changed(dispatch.thread().session());
        return lease;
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
        var result = delegate.claimOutcome(session, owner, duration, policy);
        if (result.lease() != null) changed(session.session());
        return result;
    }

    @Override
    public ClaimOutcome claimOutcome(TurnDispatch dispatch, String owner, Duration duration) {
        return claimOutcome(dispatch, owner, duration, null);
    }

    @Override
    public ClaimOutcome claimOutcome(
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy) {
        var result = delegate.claimOutcome(dispatch, owner, duration, policy);
        if (result.lease() != null) changed(dispatch.thread().session());
        return result;
    }

    @Override
    public ClaimOutcome claimForExecution(
            ThreadKey thread,
            TurnDispatch dispatch,
            String owner,
            Duration duration,
            DurableTypes.RecoveryPolicy policy,
            HarnessAdapter.Features features) {
        var result =
                delegate.claimForExecution(thread, dispatch, owner, duration, policy, features);
        if (result.lease() != null) changed(thread.session());
        return result;
    }

    @Override
    public List<TurnDispatch> pendingDispatches(int limit) {
        return delegate.pendingDispatches(limit);
    }

    @Override
    public Optional<TurnDispatch> pendingDispatch(ThreadKey key) {
        return delegate.pendingDispatch(key);
    }

    @Override
    public Optional<DispatchSchedule> dispatchSchedule(ThreadKey key) {
        return delegate.dispatchSchedule(key);
    }

    @Override
    public Optional<TurnSignal> ownerSignal(ThreadKey key, String turnId) {
        return delegate.ownerSignal(key, turnId);
    }

    @Override
    public long reserveDispatch(TurnDispatch dispatch, Duration retry, long expectedUntil) {
        return delegate.reserveDispatch(dispatch, retry, expectedUntil);
    }

    @Override
    public void confirmDispatch(TurnDispatch dispatch) {
        delegate.confirmDispatch(dispatch);
    }

    @Override
    public void renew(Lease lease, Duration duration) {
        delegate.renew(lease, duration);
    }

    @Override
    public LeaseControl leaseControl(Lease lease) {
        return delegate.leaseControl(lease);
    }

    @Override
    public TurnInputs pendingInputs(Lease lease) {
        return delegate.pendingInputs(lease);
    }

    @Override
    public LeaseControl renewControl(Lease lease, Duration duration) {
        return delegate.renewControl(lease, duration);
    }

    @Override
    public void release(Lease lease, Duration delay) {
        releaseUpdate(lease, delay);
    }

    @Override
    public DispatchSchedule releaseUpdate(Lease lease, Duration delay) {
        var schedule = delegate.releaseUpdate(lease, delay);
        changed(lease.thread(), schedule);
        return schedule;
    }

    @Override
    public Optional<LocalStorage> localStorage() {
        return delegate.localStorage();
    }

    @Override
    public RecoveryView recordFailure(Lease lease, Failure failure) {
        var result = delegate.recordFailure(lease, failure);
        changed(lease.thread());
        return result;
    }

    @Override
    public Frame frame(Lease lease) {
        return delegate.frame(lease);
    }

    @Override
    public CommitReceipt commit(Lease lease, Commit commit) {
        return commitUpdate(lease, commit).receipt();
    }

    @Override
    public CommitUpdate commitUpdate(Lease lease, Commit commit) {
        var scheduler = wakeups instanceof TurnScheduler transport ? transport : null;
        var grace = scheduler == null ? Duration.ZERO : scheduler.initialPublicationGrace();
        var result = delegate.commitUpdate(lease, commit, grace);
        if (result.firstPublication() && scheduler != null) {
            try {
                scheduler.handedOff(delegate, lease.thread(), result.schedule());
            } catch (RuntimeException error) {
                report(lease.session(), error);
            }
        } else if (commit.status().terminal()
                || commit.status() == TurnStatus.WAITING
                || commit.status() == TurnStatus.PAUSED) changed(lease.thread(), result.schedule());
        else if (!commit.events().isEmpty()
                || !commit.tools().isEmpty()
                || !commit.appliedResults().isEmpty()
                || commit.journal() != null && !commit.journal().observedResults().isEmpty()
                || !commit.consumedSignals().isEmpty()
                || !commit.steps().isEmpty()
                || commit.run() != null) changed(lease.session());
        if (result.delivery() != null) notifyThreadResult(result.delivery());
        return result;
    }

    @Override
    public List<JsonNode> journal(Lease lease, long after, int limit) {
        return delegate.journal(lease, after, limit);
    }

    @Override
    public List<JsonNode> replayJournal(Lease lease, JournalHead head, long after, int limit) {
        return delegate.replayJournal(lease, head, after, limit);
    }

    @Override
    public Optional<CommitReceipt> receipt(ThreadKey session, String turnId, String commitId) {
        return delegate.receipt(session, turnId, commitId);
    }

    @Override
    public ToolExecution execution(ThreadKey session, String executionId) {
        return delegate.execution(session, executionId);
    }

    @Override
    public DelegationView delegate(ExecutionRequest parent, DelegationTarget target) {
        var result = delegate.delegate(parent, target);
        if (result.child() != null) changed(result.child().thread());
        else changed(parent.session());
        return result;
    }

    @Override
    public Optional<DelegationView> delegation(ExecutionRequest parent) {
        return delegate.delegation(parent);
    }

    @Override
    public JobView job(ThreadKey owner, String jobId, String turnId) {
        return delegate.job(owner, jobId, turnId);
    }

    @Override
    public JobPage jobs(ThreadKey owner, TurnStatus status, String cursor, int limit) {
        return delegate.jobs(owner, status, cursor, limit);
    }

    @Override
    public JobCommandReceipt commandJob(ThreadKey owner, JobCommand command) {
        var result = delegate.commandJob(owner, command);
        var child = result.child();
        if (command.action() == JobAction.ENQUEUE) changed(child.thread());
        else if (command.action() == JobAction.INTERRUPT) {
            controlChanged(child.thread(), command.turnId());
            notifyThreadResult(new ThreadResultDelivery(child.thread(), command.turnId(), owner));
        } else {
            controlChanged(child.thread(), child.turnId());
            if (command.action() == JobAction.CANCEL)
                notifyThreadResult(new ThreadResultDelivery(child.thread(), child.turnId(), owner));
        }
        return result;
    }

    @Override
    public ExecutionResult awaitJob(ExecutionRequest waiter, String jobId, long timeoutMillis) {
        var result = delegate.awaitJob(waiter, jobId, timeoutMillis);
        changed(waiter.thread(), null);
        return result;
    }

    @Override
    public DelegationView cancelDelegation(ExecutionRequest parent, String childTurnId) {
        var result = delegate.cancelDelegation(parent, childTurnId);
        if (result.cancelRequested() && result.child() != null) {
            var child = result.child();
            controlChanged(child.thread(), child.turnId());
            notifyThreadResult(
                    new ThreadResultDelivery(child.thread(), child.turnId(), parent.thread()));
        }
        changed(parent.session());
        return result;
    }

    @Override
    public ToolExecution beginDispatch(
            Lease lease, String executionId, Executor.Capabilities capabilities) {
        var result = delegate.beginDispatch(lease, executionId, capabilities);
        changed(lease.session());
        return result;
    }

    @Override
    public JsonNode resource(Lease lease, SessionResources.Request request) {
        return delegate.resource(lease, request);
    }

    @Override
    public SessionResources.Snapshot resourceSnapshot(
            Lease lease, SessionResources.Version version) {
        return delegate.resourceSnapshot(lease, version);
    }

    @Override
    public List<SessionResources.Value> checkpointResources(ThreadKey session, long position) {
        return delegate.checkpointResources(session, position);
    }

    @Override
    public void acceptExecutionEvent(ExecutionMessages.Event event) {
        delegate.acceptExecutionEvent(event);
        changed(event.request().thread());
    }

    @Override
    public <T> T stageExecutionBatch(
            Lease lease,
            List<ExecutionRequest> requests,
            Executor.Capabilities capabilities,
            BiFunction<RecordStore.Transaction, List<ExecutionRequest>, T> stage) {
        var value = delegate.stageExecutionBatch(lease, requests, capabilities, stage);
        changed(lease.session());
        return value;
    }

    @Override
    public <T> T stageExecutionCancellation(
            Lease lease, ExecutionRequest request, Function<RecordStore.Transaction, T> stage) {
        return delegate.stageExecutionCancellation(lease, request, stage);
    }

    @Override
    public ExecutionUpdate acceptExecutionEvents(
            ThreadKey thread,
            Function<RecordStore.Transaction, List<ExecutionMessages.Event>> receive) {
        var update = delegate.acceptExecutionEvents(thread, receive);
        if (!update.accepted().isEmpty()) changed(thread, update.schedule());
        return update;
    }

    @Override
    public ToolExecutionView toolExecution(
            ThreadKey thread, String turnId, String callId, String executionId) {
        return delegate.toolExecution(thread, turnId, callId, executionId);
    }

    @Override
    public void acceptResult(Lease lease, String executionId, ExecutionResult result) {
        delegate.acceptResult(lease, executionId, result);
        changed(lease.thread(), null);
    }

    @Override
    public void acceptResult(ThreadKey session, String executionId, ExecutionResult result) {
        delegate.acceptResult(session, executionId, result);
        changed(session);
    }

    @Override
    public void signal(ThreadKey session, String turnId, Signal signal) {
        delegate.signal(session, turnId, signal);
        controlChanged(session, turnId);
    }

    @Override
    public void withdraw(ThreadKey session, String turnId, String signalId, String requestId) {
        delegate.withdraw(session, turnId, signalId, requestId);
        controlChanged(session, turnId);
    }

    @Override
    public void rejectNativeToolReconciliation(Lease lease, String signalId) {
        delegate.rejectNativeToolReconciliation(lease, signalId);
        changed(lease.thread(), null);
    }

    @Override
    public void cancel(ThreadKey session, String turnId, String requestId) {
        delegate.cancel(session, turnId, requestId);
        controlChanged(session, turnId);
    }

    @Override
    public Snapshot snapshot(ThreadKey key) {
        return delegate.snapshot(key);
    }

    @Override
    public EventPage events(ThreadKey key, String cursor, int limit) {
        return delegate.events(key, cursor, limit);
    }

    @Override
    public EventPage eventsBefore(ThreadKey key, String cursor, int limit) {
        return delegate.eventsBefore(key, cursor, limit);
    }

    @Override
    public void pruneEvents(ThreadKey key, String cursor) {
        delegate.pruneEvents(key, cursor);
    }

    @Override
    public Snapshot snapshot(SessionKey session) {
        return delegate.snapshot(session);
    }

    @Override
    public EventPage events(SessionKey session, String cursor, int limit) {
        return delegate.events(session, cursor, limit);
    }

    @Override
    public EventPage eventsBefore(SessionKey session, String cursor, int limit) {
        return delegate.eventsBefore(session, cursor, limit);
    }

    @Override
    public List<CheckpointCandidate> checkpointHistory(ThreadKey key, long after, int limit) {
        return delegate.checkpointHistory(key, after, limit);
    }

    @Override
    public List<CheckpointMetadata> checkpoints(ThreadKey session, long after, int limit) {
        return delegate.checkpoints(session, after, limit);
    }

    @Override
    public CheckpointView checkpoint(ThreadKey session, long position) {
        return delegate.checkpoint(session, position);
    }

    @Override
    public List<JsonNode> checkpointJournal(
            ThreadKey session, long position, long after, int limit) {
        return delegate.checkpointJournal(session, position, after, limit);
    }

    @Override
    public CommitReceipt restore(Restoration restoration) {
        var receipt = delegate.restore(restoration);
        changed(restoration.target().key());
        return receipt;
    }

    @Override
    public void pruneEvents(SessionKey session, String throughCursor) {
        delegate.pruneEvents(session, throughCursor);
        changed(session);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
