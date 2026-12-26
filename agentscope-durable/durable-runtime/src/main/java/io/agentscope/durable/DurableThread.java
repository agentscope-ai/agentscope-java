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
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableTypes.CheckpointCandidate;
import io.agentscope.durable.DurableTypes.CheckpointMetadata;
import io.agentscope.durable.DurableTypes.CommandReceipt;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.HistoryPage;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.JobCommandReceipt;
import io.agentscope.durable.DurableTypes.JobPage;
import io.agentscope.durable.DurableTypes.JobView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadView;
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Persistent Agent context and FIFO task scope; handles carry identity, never cached state. */
public final class DurableThread {
    private final DurableRuntime runtime;
    private final DurableSession session;
    private final ThreadKey key;

    DurableThread(DurableRuntime runtime, DurableSession session, String threadId) {
        this.runtime = runtime;
        this.session = session;
        this.key = new ThreadKey(session.key(), threadId);
    }

    public ThreadKey key() {
        return key;
    }

    DurableRuntime runtime() {
        return runtime;
    }

    public DurableSession session() {
        return session;
    }

    JsonNode call(String operation, Object... fields) {
        Object[] values = new Object[fields.length + 2];
        values[0] = "threadId";
        values[1] = key.threadId();
        System.arraycopy(fields, 0, values, 2, fields.length);
        return session.call(operation, values);
    }

    /** Committed consumption across all Turns in this Thread. */
    public DurableUsage usage() {
        return DurableJson.convert(call("getUsage"), DurableUsage.class);
    }

    public ThreadView view() {
        return DurableJson.convert(call("getThread"), ThreadView.class);
    }

    /** Latest committed application value for this Thread. */
    public <T> ThreadState.Value<T> state(ThreadState<T> definition) {
        return definition.read(
                DurableJson.convert(
                        call("getThreadState", "name", definition.name()),
                        ThreadState.Stored.class));
    }

    public ThreadView close() {
        return DurableJson.convert(call("closeThread"), ThreadView.class);
    }

    public TurnPage listTurns(String cursor, int limit) {
        return DurableJson.convert(
                call("listTurns", "cursor", cursor, "limit", limit), TurnPage.class);
    }

    public HistoryPage history(String cursor, int limit) {
        return DurableJson.convert(
                call("history", "cursor", cursor, "limit", limit), HistoryPage.class);
    }

    public JobView getJob(String jobId, String turnId) {
        return DurableJson.convert(call("getJob", "jobId", jobId, "turnId", turnId), JobView.class);
    }

    public JobPage listJobs(TurnStatus status, String cursor, int limit) {
        return DurableJson.convert(
                call("listJobs", "status", status, "cursor", cursor, "limit", limit),
                JobPage.class);
    }

    public JobCommandReceipt commandJob(JobCommand command) {
        return DurableJson.convert(call("commandJob", "command", command), JobCommandReceipt.class);
    }

    public DurableTurn submit(String requestId, Input input) {
        var receipt =
                DurableJson.convert(
                        call("submit", "requestId", requestId, "input", input), TurnReceipt.class);
        if (!key.equals(receipt.thread()))
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Admission belongs to another Thread");
        return new DurableTurn(this, receipt.turnId());
    }

    public DurableTurn submit(String requestId, String text) {
        return submit(requestId, Input.text(text));
    }

    /** Updates an unstarted user input at its current revision. */
    public CommandReceipt editQueuedInput(
            String requestId, String turnId, long expectedInputRevision, Input input) {
        return DurableJson.convert(
                call(
                        "editQueuedInput",
                        "requestId",
                        requestId,
                        "turnId",
                        turnId,
                        "expectedInputRevision",
                        expectedInputRevision,
                        "input",
                        input),
                CommandReceipt.class);
    }

    /** Moves an unstarted user's current input to the active Turn on this Thread. */
    public CommandReceipt convertQueuedToSteer(
            String requestId,
            String sourceTurnId,
            String targetTurnId,
            long expectedInputRevision) {
        return DurableJson.convert(
                call(
                        "convertQueuedToSteer",
                        "requestId",
                        requestId,
                        "sourceTurnId",
                        sourceTurnId,
                        "targetTurnId",
                        targetTurnId,
                        "expectedInputRevision",
                        expectedInputRevision),
                CommandReceipt.class);
    }

    public DurableTurn getTurn(String turnId) {
        call("getTurn", "turnId", turnId);
        return new DurableTurn(this, turnId);
    }

    /**
     * Wraps an existing Turn without reading its record; the first state read validates it. Used
     * when the Turn was just returned by {@link #listTurns} and its metadata is already known.
     */
    public DurableTurn turn(String turnId) {
        return new DurableTurn(this, turnId);
    }

    private EventFilter filter() {
        return new EventFilter(key.threadId(), null, null);
    }

    public EventPage listEvents(String cursor, int limit) {
        return session.listEvents(filter(), cursor, limit);
    }

    public EventPage listEventsBefore(String cursor, int limit) {
        return session.listEventsBefore(filter(), cursor, limit);
    }

    public SessionEventStream streamEvents(EventStreamOptions options) {
        return session.streamEvents(filter(), options);
    }

    public Snapshot snapshot() {
        return session.snapshot(filter());
    }

    public SessionEventSubscription subscribeEvents(
            EventStreamOptions options, Consumer<SessionStreamEvent> events) {
        return session.subscribeEvents(filter(), options, events);
    }

    public List<CheckpointMetadata> checkpoints(long after, int limit) {
        return List.of(
                DurableJson.convert(
                        call("checkpoints", "after", after, "limit", limit),
                        CheckpointMetadata[].class));
    }

    /** List historical positions with settlement and eligibility on the serving Runtime. */
    public List<CheckpointCandidate> checkpointHistory(long after, int limit) {
        return List.of(
                DurableJson.convert(
                        call("checkpointHistory", "after", after, "limit", limit),
                        CheckpointCandidate[].class));
    }

    public CommitReceipt restore(long position, long expectedPosition, String requestId) {
        return DurableJson.convert(
                call(
                        "restore",
                        "position",
                        position,
                        "expectedPosition",
                        expectedPosition,
                        "requestId",
                        requestId),
                CommitReceipt.class);
    }

    public DurableThread fork(long position, ThreadKey target, String requestId) {
        call("fork", "position", position, "target", target, "requestId", requestId);
        return runtime.getSession(target.session()).getThread(target.threadId());
    }

    /** Atomically creates a separate Session with this checkpoint as its initial baseline. */
    public DurableSession forkSession(long position, SessionKey target, String requestId) {
        var created =
                DurableJson.convert(
                        call(
                                "forkSession",
                                "position",
                                position,
                                "target",
                                target,
                                "requestId",
                                requestId),
                        SessionView.class);
        return new DurableSession(runtime, created.key());
    }

    public CompletionStage<TurnView> call(String requestId, Input input, Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("Positive timeout required");
        timeout.toNanos();
        return submit(requestId, input).await(timeout);
    }

    CompletionStage<TurnView> await(String turnId, Duration timeout) {
        return runtime.await(this, turnId, timeout);
    }
}
